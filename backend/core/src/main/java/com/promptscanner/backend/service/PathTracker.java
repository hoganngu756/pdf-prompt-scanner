package com.promptscanner.backend.service;

import org.apache.pdfbox.contentstream.PDFStreamEngine;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSNumber;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.state.PDGraphicsState;
import org.apache.pdfbox.util.Matrix;

import java.awt.BasicStroke;
import java.awt.geom.AffineTransform;
import java.awt.geom.Area;
import java.awt.geom.Path2D;
import java.awt.geom.PathIterator;
import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Follows the operators that build and paint paths and images, which
 * PDFTextStripper ignores, and records what they paint in {@link PaintedShapes}.
 */
final class PathTracker {

    private final PDFStreamEngine engine;
    private final PaintedShapes painted;
    private final BooleanSupplier multiplied;
    /** Highlighter colours are well below this against white; 21 is black. */
    private static final float MAX_TINT_CONTRAST = 7f;

    /** Rectangles added to the current path, waiting for a paint operator. */
    private final List<Shape> pendingRectangles = new ArrayList<>();

    /** Corners of the subpath being drawn with m/l, to see whether it is a rectangle. */
    private final List<float[]> subpath = new ArrayList<>();
    private boolean subpathIsRectangle = false;

    /** The subpath has curves (a rounded corner, a circle): a rectangle only if it nearly fills its box. */
    private boolean subpathHasCurve = false;

    /** The box around the points past {@link #MAX_SUBPATH_POINTS}, or null when there are none. */
    private float[] subpathExcess = null;

    /** Smallest share of its bounding box a curved shape must fill to count as a rounded rectangle. */
    private static final double MIN_ROUNDED_FILL_RATIO = 0.9;
    private static final int MAX_SUBPATH_POINTS = 512;

    /** The clip set by the last "W n" (minX, minY, maxX, maxY), or null when none. A shading fills it. */
    private float[] clip = null;
    private boolean clipRequested = false;
    private final ArrayDeque<float[]> clipStack = new ArrayDeque<>();
    private static final float[] NO_CLIP = new float[0];
    private static final int MAX_PENDING_RECTANGLES = 1_000;

    /** A shape this opaque hides what is behind it and sets the text's background. */
    static final float OPAQUE_ALPHA = 0.5f;

    /**
     * The path being built, in the PDF's own coordinates, for when it is
     * stroked: a line thick enough is painted over whatever lies beneath it,
     * just as a filled box is.
     */
    private final Path2D.Float strokePath = new Path2D.Float();
    private int strokePathPoints = 0;
    private boolean strokePathTooLong = false;
    private static final int MAX_STROKE_PATH_POINTS = 4_096;

    /** A stroke thinner than this on the page is a rule, an underline or a strikethrough. */
    private static final float MIN_COVER_STROKE_PT = 2f;

    PathTracker(PDFStreamEngine engine, PaintedShapes painted) {
        this(engine, painted, null);
    }

    /**
     * @param multiplied for content drawn after all the page's text, which can
     *                   only cover it: tells whether what is painted now is
     *                   multiplied with what lies beneath, as a highlighter's
     *                   ink is. Null for the page's own content.
     */
    PathTracker(PDFStreamEngine engine, PaintedShapes painted, BooleanSupplier multiplied) {
        this.engine = engine;
        this.painted = painted;
        this.multiplied = multiplied;
    }

    private void paint(PaintedShapes.Fill fill) {
        if (multiplied == null) {
            painted.addFill(fill);
            return;
        }
        // Multiplied by a pale colour, text keeps its contrast with the page; only
        // a dark one drowns it
        boolean tint = multiplied.getAsBoolean() && fill.rgb() != null && fill.rgb().length >= 3
                && Contrast.againstWhite(fill.rgb()) < MAX_TINT_CONTRAST;
        if (!tint) {
            painted.addFill(fill.asCover());
        }
    }

    void startPage() {
        pendingRectangles.clear();
        resetSubpath();
        resetStrokePath();
        clip = null;
        clipRequested = false;
        clipStack.clear();
    }

    /** Follows one operator of the page's content, before the engine carries it out. */
    void track(String operator, List<COSBase> operands) {
        trackFilledRectangles(operator, operands);
        trackStrokes(operator, operands);
    }

    /**
     * A shape added to the current path: its box, its outline unless it is a
     * rectangle, and its corners in the order drawn (which way round it goes
     * decides, under the nonzero rule, whether it is a hole). {@code approximate}
     * when only the box is known, because the outline was past a limit: what is
     * painted lies somewhere inside it.
     */
    private record Shape(float[] box, float[] polygon, float[] corners, boolean approximate) {
        static Shape within(float[] b) {
            return new Shape(b, null, new float[] {b[0], b[1], b[2], b[1], b[2], b[3], b[0], b[3]}, true);
        }
    }

    /** Subpaths of one fill checked against each other for holes; more are taken as separate shapes. */
    private static final int MAX_COMPOUND_PARTS = 64;
    private static final int MAX_POLYGON_POINTS_PER_SHAPE = 128;

    /**
     * Remembers the rectangles that are filled, so text drawn over one is judged
     * against that colour and not against an assumed white page. A heading in
     * white on a dark banner is ordinary design; the same colour as its banner
     * is not. Only rectangles are followed: they are what banners, table headers
     * and page backgrounds are made of. They are read however they are drawn: the
     * {@code re} operator, a closed four-corner path ({@code m}/{@code l}, as
     * pdf-lib emits), or a path with rounded corners ({@code c}, as browsers
     * emit for {@code border-radius}) that still fills nearly all of its box.
     * A fill whose colour is a gradient or pattern, and any image drawn beneath
     * text, is remembered as "unknown", so text on it is neither trusted nor
     * reported as hidden.
     */
    private void trackFilledRectangles(String operator, List<COSBase> operands) {
        try {
            switch (operator) {
                case "m" -> {
                    endSubpath();
                    addSubpathPoints(operands, 2, false);
                }
                case "l" -> addSubpathPoints(operands, 2, false);
                case "c" -> addSubpathPoints(operands, 6, true);
                case "v", "y" -> addSubpathPoints(operands, 4, true);
                case "re" -> {
                    if (operands.size() >= 4
                            && operands.stream().allMatch(o -> o instanceof COSNumber)) {
                        float x = ((COSNumber) operands.get(0)).floatValue();
                        float y = ((COSNumber) operands.get(1)).floatValue();
                        float w = ((COSNumber) operands.get(2)).floatValue();
                        float h = ((COSNumber) operands.get(3)).floatValue();
                        Matrix ctm = engine.getGraphicsState().getCurrentTransformationMatrix();
                        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
                        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
                        float[] corners = new float[8];
                        int i = 0;
                        // In the order re draws them, so the direction is kept
                        for (float[] corner : new float[][] {{x, y}, {x + w, y}, {x + w, y + h}, {x, y + h}}) {
                            Point2D.Float point = ctm.transformPoint(corner[0], corner[1]);
                            corners[i++] = point.x;
                            corners[i++] = point.y;
                            minX = Math.min(minX, point.x);
                            maxX = Math.max(maxX, point.x);
                            minY = Math.min(minY, point.y);
                            maxY = Math.max(maxY, point.y);
                        }
                        addPending(new Shape(new float[] {minX, minY, maxX, maxY}, null, corners, false));
                    }
                }
                case "f", "F", "f*", "B", "B*", "b", "b*" -> {
                    endSubpath();
                    if (!pendingRectangles.isEmpty()
                            && engine.getGraphicsState().getNonStrokeAlphaConstant() >= OPAQUE_ALPHA) {
                        float[] rgb = Contrast.ofFill(engine.getGraphicsState());
                        if (pendingRectangles.size() > 1 && pendingRectangles.size() <= MAX_COMPOUND_PARTS
                                && anyOverlap(pendingRectangles)) {
                            addCompoundFill(rgb != null ? rgb : PaintedShapes.UNKNOWN_BACKGROUND,
                                    operator.endsWith("*"));
                            pendingRectangles.clear();
                            return;
                        }
                        for (Shape shape : pendingRectangles) {
                            float[] b = shape.box();
                            paint(new PaintedShapes.Fill(b[0], b[1], b[2], b[3],
                                    rgb != null && !shape.approximate() ? rgb : PaintedShapes.UNKNOWN_BACKGROUND,
                                    shape.polygon()));
                        }
                    }
                    pendingRectangles.clear();
                }
                case "q" -> clipStack.push(clip != null ? clip : NO_CLIP);
                case "Q" -> {
                    if (!clipStack.isEmpty()) {
                        float[] saved = clipStack.pop();
                        clip = saved == NO_CLIP ? null : saved;
                    }
                }
                case "W", "W*" -> clipRequested = true;
                // A gradient painted straight into the clip, as WebKit and others do
                case "sh" -> {
                    float[] area = clip;
                    if (area == null) {
                        PDRectangle crop = engine.getCurrentPage().getCropBox();
                        area = new float[] {crop.getLowerLeftX(), crop.getLowerLeftY(),
                                crop.getUpperRightX(), crop.getUpperRightY()};
                    }
                    paint(new PaintedShapes.Fill(area[0], area[1], area[2], area[3], PaintedShapes.UNKNOWN_BACKGROUND, null));
                }
                // An image drawn under text: its colours are not known, whatever it is for
                case "Do" -> {
                    if (operands.size() == 1 && operands.get(0) instanceof COSName name
                            && engine.getResources() != null && engine.getResources().isImageXObject(name)) {
                        addImage();
                    }
                }
                // An inline image, written into the content stream itself
                case "BI" -> addImage();
                // Ends a path without painting it (also how a clip is finished)
                case "n" -> {
                    endSubpath();
                    if (clipRequested && !pendingRectangles.isEmpty()) {
                        float[] added = unionOf(pendingRectangles);
                        clip = intersect(clip, added);
                        // Into PDFBox's own state as well, which saves and restores
                        // it with q and Q and around form XObjects, so a clip ends
                        // where the PDF ends it. The rectangles' outer box, so the
                        // area kept is never smaller than what the PDF shows.
                        engine.getGraphicsState().intersectClippingPath(new Area(
                                new Rectangle2D.Float(added[0], added[1],
                                        Math.max(0, added[2] - added[0]), Math.max(0, added[3] - added[1]))));
                    }
                    clipRequested = false;
                    pendingRectangles.clear();
                    resetSubpath();
                }
                case "S", "s" -> {
                    clipRequested = false;
                    pendingRectangles.clear();
                    resetSubpath();
                }
                default -> { }
            }
        } catch (Exception e) {
            // Background tracking is best-effort: without it text is judged on white.
            pendingRectangles.clear();
            resetSubpath();
        }
    }

    /** Adds a shape to the current path; past the limit, the last one grows to take in the rest. */
    private void addPending(Shape shape) {
        if (pendingRectangles.size() < MAX_PENDING_RECTANGLES) {
            pendingRectangles.add(shape);
            return;
        }
        int last = pendingRectangles.size() - 1;
        pendingRectangles.set(last, Shape.within(PaintedShapes.union(pendingRectangles.get(last).box(), shape.box())));
    }

    /** Remembers the area an image is drawn into, the unit square under the current transform. */
    private void addImage() {
        Matrix ctm = engine.getGraphicsState().getCurrentTransformationMatrix();
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (float[] corner : new float[][] {{0, 0}, {1, 0}, {0, 1}, {1, 1}}) {
            Point2D.Float point = ctm.transformPoint(corner[0], corner[1]);
            minX = Math.min(minX, point.x);
            maxX = Math.max(maxX, point.x);
            minY = Math.min(minY, point.y);
            maxY = Math.max(maxY, point.y);
        }
        paint(new PaintedShapes.Fill(minX, minY, maxX, maxY, PaintedShapes.UNKNOWN_BACKGROUND, null));
    }

    /**
     * Follows the path for stroking, so a thick line drawn over text counts as
     * covering it. Only the outline the stroke paints counts: a frame drawn
     * around a paragraph covers its edge, not the words inside. Stroked lines
     * only cover; they are not taken as the background of text drawn on them.
     */
    private void trackStrokes(String operator, List<COSBase> operands) {
        try {
            switch (operator) {
                case "m" -> {
                    float[] p = numbers(operands, 2);
                    if (p != null && strokePathHasRoom(1)) {
                        strokePath.moveTo(p[0], p[1]);
                    }
                }
                case "l" -> {
                    float[] p = numbers(operands, 2);
                    if (p != null && strokePathHasRoom(1)) {
                        strokePath.lineTo(p[0], p[1]);
                    }
                }
                case "c" -> {
                    float[] p = numbers(operands, 6);
                    if (p != null && strokePathHasRoom(3)) {
                        strokePath.curveTo(p[0], p[1], p[2], p[3], p[4], p[5]);
                    }
                }
                case "v" -> {
                    float[] p = numbers(operands, 4);
                    Point2D current = strokePath.getCurrentPoint();
                    if (p != null && current != null && strokePathHasRoom(3)) {
                        strokePath.curveTo((float) current.getX(), (float) current.getY(), p[0], p[1], p[2], p[3]);
                    }
                }
                case "y" -> {
                    float[] p = numbers(operands, 4);
                    if (p != null && strokePathHasRoom(3)) {
                        strokePath.curveTo(p[0], p[1], p[2], p[3], p[2], p[3]);
                    }
                }
                case "re" -> {
                    float[] p = numbers(operands, 4);
                    if (p != null && strokePathHasRoom(4)) {
                        strokePath.moveTo(p[0], p[1]);
                        strokePath.lineTo(p[0] + p[2], p[1]);
                        strokePath.lineTo(p[0] + p[2], p[1] + p[3]);
                        strokePath.lineTo(p[0], p[1] + p[3]);
                        strokePath.closePath();
                    }
                }
                case "h" -> strokePath.closePath();
                case "s", "b", "b*" -> {
                    strokePath.closePath();
                    addStroke();
                    resetStrokePath();
                }
                case "S", "B", "B*" -> {
                    addStroke();
                    resetStrokePath();
                }
                case "f", "F", "f*", "n" -> resetStrokePath();
                default -> { }
            }
        } catch (Exception e) {
            // A path that cannot be followed (a line with no start) is not a cover
            resetStrokePath();
        }
    }

    private boolean strokePathHasRoom(int points) {
        if (strokePathPoints + points > MAX_STROKE_PATH_POINTS) {
            strokePathTooLong = true;
            return false;
        }
        strokePathPoints += points;
        return true;
    }

    private void resetStrokePath() {
        strokePath.reset();
        strokePathPoints = 0;
        strokePathTooLong = false;
    }

    /** The first {@code count} operands as numbers, or null when they are not all numbers. */
    private static float[] numbers(List<COSBase> operands, int count) {
        if (operands.size() < count) {
            return null;
        }
        float[] values = new float[count];
        for (int i = 0; i < count; i++) {
            if (!(operands.get(i) instanceof COSNumber number)) {
                return null;
            }
            values[i] = number.floatValue();
        }
        return values;
    }

    /**
     * Remembers the area an opaque stroke paints, when the line is thick enough
     * to hide text. A path too long to follow, or an outline past the page's
     * budget, is kept as its box: that only sends the text beneath it on to be
     * checked against a drawing of the page.
     */
    private void addStroke() {
        PDGraphicsState state = engine.getGraphicsState();
        if (strokePathPoints == 0
                || state.getAlphaConstant() < OPAQUE_ALPHA) {
            return;
        }
        AffineTransform toPage = state.getCurrentTransformationMatrix().createAffineTransform();
        float width = state.getLineWidth();
        if (width * Math.sqrt(Math.abs(toPage.getDeterminant())) < MIN_COVER_STROKE_PT) {
            return;
        }
        java.awt.Shape area;
        if (strokePathTooLong) {
            Rectangle2D box = strokePath.getBounds2D();
            area = new Rectangle2D.Double(box.getX() - width / 2, box.getY() - width / 2,
                    box.getWidth() + width, box.getHeight() + width);
        } else {
            int cap = Math.max(0, Math.min(2, state.getLineCap()));
            int join = Math.max(0, Math.min(2, state.getLineJoin()));
            area = new BasicStroke(width, cap, join, Math.max(1f, state.getMiterLimit()))
                    .createStrokedShape(strokePath);
        }
        area = toPage.createTransformedShape(area);
        Rectangle2D box = area.getBounds2D();
        float minX = (float) box.getMinX(), minY = (float) box.getMinY();
        float maxX = (float) box.getMaxX(), maxY = (float) box.getMaxY();

        List<float[]> parts = new ArrayList<>();
        List<Float> part = new ArrayList<>();
        int points = 0;
        float[] segment = new float[6];
        for (PathIterator it = area.getPathIterator(null, 0.5); !it.isDone(); it.next()) {
            int type = it.currentSegment(segment);
            if (type == PathIterator.SEG_MOVETO && !part.isEmpty()) {
                parts.add(toArray(part));
                part.clear();
            }
            if (type != PathIterator.SEG_CLOSE) {
                part.add(segment[0]);
                part.add(segment[1]);
                points++;
            }
            if (!painted.hasRoomForPoints(points)) {
                paint(new PaintedShapes.Fill(minX, minY, maxX, maxY, PaintedShapes.UNKNOWN_BACKGROUND,
                        null, null, false, true));
                return;
            }
        }
        if (!part.isEmpty()) {
            parts.add(toArray(part));
        }
        if (parts.isEmpty()) {
            return;
        }
        painted.countPoints(points);
        // A stroke's outline is filled by the nonzero rule
        paint(new PaintedShapes.Fill(minX, minY, maxX, maxY, PaintedShapes.UNKNOWN_BACKGROUND, null,
                parts.toArray(float[][]::new), false, true));
    }

    private static float[] toArray(List<Float> values) {
        float[] array = new float[values.size()];
        for (int i = 0; i < array.length; i++) {
            array[i] = values.get(i);
        }
        return array;
    }

    /** True when two of the shapes overlap by more than a hairline, so one may cut a hole in another. */
    private static boolean anyOverlap(List<Shape> shapes) {
        for (int i = 0; i < shapes.size(); i++) {
            float[] a = shapes.get(i).box();
            for (int j = i + 1; j < shapes.size(); j++) {
                float[] b = shapes.get(j).box();
                if (Math.min(a[2], b[2]) - Math.max(a[0], b[0]) > 0.5f
                        && Math.min(a[3], b[3]) - Math.max(a[1], b[1]) > 0.5f) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * One fill of several overlapping subpaths, kept whole so that a hole is a
     * hole: the white middle of a ring, or of a warning triangle drawn as an
     * outer and an inner path, is not the ring's colour. Too many points for
     * the page budget, and the area is taken as unknown.
     */
    private void addCompoundFill(float[] rgb, boolean evenOdd) {
        float[] box = unionOf(pendingRectangles);
        int points = pendingRectangles.stream().mapToInt(s -> s.corners().length / 2).sum();
        if (!painted.hasRoomForPoints(points)
                || pendingRectangles.stream().anyMatch(Shape::approximate)) {
            paint(new PaintedShapes.Fill(box[0], box[1], box[2], box[3], PaintedShapes.UNKNOWN_BACKGROUND, null));
            return;
        }
        painted.countPoints(points);
        float[][] parts = pendingRectangles.stream().map(Shape::corners).toArray(float[][]::new);
        paint(new PaintedShapes.Fill(box[0], box[1], box[2], box[3], rgb, null, parts, evenOdd));
    }

    private static float[] unionOf(List<Shape> shapes) {
        float[] union = null;
        for (Shape shape : shapes) {
            union = PaintedShapes.union(union, shape.box());
        }
        return union;
    }

    private static float[] intersect(float[] current, float[] added) {
        if (current == null) {
            return added;
        }
        return new float[] {Math.max(current[0], added[0]), Math.max(current[1], added[1]),
                Math.min(current[2], added[2]), Math.min(current[3], added[3])};
    }

    private void resetSubpath() {
        subpath.clear();
        subpathIsRectangle = false;
        subpathHasCurve = false;
        subpathExcess = null;
    }

    /** Adds the points of an m, l, c, v or y operator, in page coordinates. */
    private void addSubpathPoints(List<COSBase> operands, int numbers, boolean curve) {
        if (operands.size() < numbers
                || !operands.subList(0, numbers).stream().allMatch(o -> o instanceof COSNumber)) {
            resetSubpath();
            return;
        }
        if (subpath.isEmpty()) {
            subpathIsRectangle = true;
        }
        boolean tooLong = subpathExcess != null || subpath.size() + numbers / 2 > MAX_SUBPATH_POINTS;
        subpathHasCurve |= curve;
        Matrix ctm = engine.getGraphicsState().getCurrentTransformationMatrix();
        for (int i = 0; i < numbers; i += 2) {
            Point2D.Float point = ctm.transformPoint(
                    ((COSNumber) operands.get(i)).floatValue(),
                    ((COSNumber) operands.get(i + 1)).floatValue());
            if (tooLong) {
                subpathExcess = PaintedShapes.union(subpathExcess, new float[] {point.x, point.y, point.x, point.y});
            } else {
                subpath.add(new float[] {point.x, point.y});
            }
        }
    }

    /** Ends the m/l/c subpath, keeping it as a rectangle if it is one, or fills its box almost fully. */
    private void endSubpath() {
        try {
            int count = subpath.size();
            if (!subpathIsRectangle || count < 3) {
                return;
            }
            float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
            float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
            for (float[] p : subpath) {
                minX = Math.min(minX, p[0]);
                maxX = Math.max(maxX, p[0]);
                minY = Math.min(minY, p[1]);
                maxY = Math.max(maxY, p[1]);
            }
            if (subpathExcess != null) {
                addPending(Shape.within(PaintedShapes.union(subpathExcess, new float[] {minX, minY, maxX, maxY})));
                return;
            }
            if (!(maxX > minX && maxY > minY)) {
                return;
            }
            boolean accepted;
            float[] outline = null;
            if (!subpathHasCurve) {
                // Four corners (and optionally the start again), each on a corner of the box
                boolean corners = count == 4 || (count == 5 && sameCorner(subpath.get(0), subpath.get(4)));
                for (int i = 0; corners && i < 4; i++) {
                    float[] p = subpath.get(i);
                    corners = (near(p[0], minX) || near(p[0], maxX)) && (near(p[1], minY) || near(p[1], maxY));
                }
                accepted = corners;
            } else {
                // A circle, a triangle or a leaf is not a background for the whole box.
                // A rounded rectangle fills nearly all of it, whatever the corner radius.
                accepted = polygonArea(subpath) >= MIN_ROUNDED_FILL_RATIO * (maxX - minX) * (maxY - minY);
            }
            // A finely drawn circle (draw.io emits ~190 points) is thinned to every
            // n-th point rather than dropped: dropped, the badge was forgotten and
            // the white digit on it was judged against the page.
            int stride = (count + MAX_POLYGON_POINTS_PER_SHAPE - 1) / MAX_POLYGON_POINTS_PER_SHAPE;
            int kept = (count + stride - 1) / stride;
            float[] points = new float[kept * 2];
            for (int i = 0; i < kept; i++) {
                points[2 * i] = subpath.get(i * stride)[0];
                points[2 * i + 1] = subpath.get(i * stride)[1];
            }
            if (!accepted && !painted.hasRoomForPoints(kept)) {
                addPending(Shape.within(new float[] {minX, minY, maxX, maxY}));
                return;
            }
            if (!accepted) {
                // Not a box: a circle, a triangle, a leaf. Kept by its outline.
                outline = points;
                painted.countPoints(kept);
            }
            addPending(new Shape(new float[] {minX, minY, maxX, maxY}, outline, points, false));
        } finally {
            resetSubpath();
        }
    }

    /** Shoelace area of the points taken in order, curve control points included. */
    private static double polygonArea(List<float[]> points) {
        double sum = 0;
        for (int i = 0; i < points.size(); i++) {
            float[] a = points.get(i);
            float[] b = points.get((i + 1) % points.size());
            sum += (double) a[0] * b[1] - (double) b[0] * a[1];
        }
        return Math.abs(sum) / 2;
    }

    private static boolean near(float a, float b) {
        return Math.abs(a - b) < 0.5f;
    }

    private static boolean sameCorner(float[] a, float[] b) {
        return near(a[0], b[0]) && near(a[1], b[1]);
    }
}
