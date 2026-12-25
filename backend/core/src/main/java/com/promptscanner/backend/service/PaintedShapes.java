package com.promptscanner.backend.service;

import org.apache.pdfbox.contentstream.PDFStreamEngine;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.text.TextPosition;
import org.apache.pdfbox.util.Matrix;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * The shapes and images painted on a page, in order, so that text can be judged
 * against what lies under it and what was painted over it.
 */
final class PaintedShapes {

    private final PDFStreamEngine engine;

    /** Filled rectangles painted so far on this page, in drawing order. */
    private final List<Fill> fills = new ArrayList<>();

    /** How many fills had been painted when each glyph was drawn: those after it may cover it. */
    private final Map<TextPosition, Integer> fillsBeforeGlyph = new IdentityHashMap<>();

    /** Glyph-against-later-fill tests made on this page, against {@link #MAX_COVER_WORK_PER_PAGE}. */
    private long coverWork = 0;
    private boolean coverWorkExceeded = false;
    private int pagesNotCheckedForCover = 0;

    /**
     * Tests allowed per page. A page of text followed by thousands of shapes
     * could otherwise make this quadratic; past it, the page is reported as not
     * fully checked rather than passed as clean.
     */
    private static final long MAX_COVER_WORK_PER_PAGE = 20_000_000L;

    /** Stands for a fill whose colour cannot be worked out: a gradient, pattern or image. */
    static final float[] UNKNOWN_BACKGROUND = new float[0];

    /**
     * Shapes remembered one by one per page. Past it the oldest are merged into
     * a box rather than new ones forgotten: 2,000 specks drawn first would
     * otherwise let a white box over text go unnoticed.
     */
    private static final int MAX_FILLS_PER_PAGE = 2_000;

    /** How many of this page's shapes have been merged; the ones in {@link #fills} came after them. */
    private int mergedFills = 0;

    /** The box around every merged shape, any of which may have been drawn over text. */
    private float[] mergedCover = null;

    /** The box around the merged shapes that can be a background, whose colours are no longer known. */
    private float[] mergedBackground = null;

    PaintedShapes(PDFStreamEngine engine) {
        this.engine = engine;
    }

    void startPage() {
        fills.clear();
        mergedFills = 0;
        mergedCover = null;
        mergedBackground = null;
        fillsBeforeGlyph.clear();
        coverWork = 0;
        coverWorkExceeded = false;
        polygonPointsStored = 0;
        polygonWork = 0;
    }

    /** Remembers what had been painted when the glyph was drawn. */
    void glyphDrawn(TextPosition tp) {
        fillsBeforeGlyph.put(tp, mergedFills + fills.size());
    }

    /** Whether this many more outline points fit in the page's budget. */
    boolean hasRoomForPoints(int points) {
        return polygonPointsStored + points <= MAX_POLYGON_POINTS_PER_PAGE;
    }

    void countPoints(int points) {
        polygonPointsStored += points;
    }

    /**
     * A filled shape in page coordinates and its colour. {@code polygon} is null for a
     * rectangle; otherwise the outline as x,y pairs (curve control points included),
     * so text beside a circle's box is not taken to be on the circle.
     */
    record Fill(float minX, float minY, float maxX, float maxY, float[] rgb, float[] polygon,
                float[][] parts, boolean evenOdd, boolean coverOnly) {
        Fill(float minX, float minY, float maxX, float maxY, float[] rgb, float[] polygon) {
            this(minX, minY, maxX, maxY, rgb, polygon, null, false, false);
        }

        Fill(float minX, float minY, float maxX, float maxY, float[] rgb, float[] polygon,
             float[][] parts, boolean evenOdd) {
            this(minX, minY, maxX, maxY, rgb, polygon, parts, evenOdd, false);
        }

        /** The same shape where it can only cover text, not be the background of any. */
        Fill asCover() {
            return new Fill(minX, minY, maxX, maxY, rgb, polygon, parts, evenOdd, true);
        }

        float[] box() {
            return new float[] {minX, minY, maxX, maxY};
        }

        int outlinePoints() {
            int points = polygon != null ? polygon.length / 2 : 0;
            if (parts != null) {
                for (float[] part : parts) {
                    points += part.length / 2;
                }
            }
            return points;
        }
    }

    /** Outline points kept per page, and vertex tests allowed per page, so shapes stay bounded. */
    private static final int MAX_POLYGON_POINTS_PER_PAGE = 20_000;
    private static final long MAX_POLYGON_WORK_PER_PAGE = 20_000_000L;
    private int polygonPointsStored = 0;
    private long polygonWork = 0;

    /** Pages where the search for covered text ran out of its work budget. */
    int getPagesNotCheckedForCover() {
        return pagesNotCheckedForCover;
    }

    /** Gives up on finding all the covered text of this page, which is then reported as not fully checked. */
    void leaveUnchecked() {
        if (!coverWorkExceeded) {
            coverWorkExceeded = true;
            pagesNotCheckedForCover++;
        }
    }

    /** The box around everything painted so far, or null when nothing was. */
    float[] bounds() {
        float[] all = mergedCover;
        for (Fill fill : fills) {
            all = union(all, fill.box());
        }
        return all;
    }

    /** Whether an opaque fill or image painted after the glyph reaches its middle. */
    boolean isCoveredLater(TextPosition tp) {
        Integer before = fillsBeforeGlyph.get(tp);
        if (before == null || before >= mergedFills + fills.size() || coverWorkExceeded) {
            return false;
        }
        try {
            float[] middle = GlyphGeometry.middleOf(tp);
            PDRectangle crop = engine.getCurrentPage().getCropBox();
            float x = middle[0] + crop.getLowerLeftX();
            float y = middle[1] + crop.getLowerLeftY();
            if (before < mergedFills && contains(mergedCover, x, y)) {
                return true;
            }
            for (int i = Math.max(0, before - mergedFills); i < fills.size(); i++) {
                if (++coverWork > MAX_COVER_WORK_PER_PAGE) {
                    leaveUnchecked();
                    return false;
                }
                if (paints(fills.get(i), x, y)) {
                    return true;
                }
            }
        } catch (Exception e) {
            // not known to be covered
        }
        return false;
    }

    /**
     * Whether the fill paints the point. Past the page's budget for outline
     * tests, any point in its box counts: that only sends the text on to be
     * checked against a drawing of the page.
     */
    private boolean paints(Fill fill, float x, float y) {
        if (x < fill.minX() || x > fill.maxX() || y < fill.minY() || y > fill.maxY()) {
            return false;
        }
        if (fill.parts() == null && fill.polygon() == null) {
            return true;
        }
        if (polygonWork > MAX_POLYGON_WORK_PER_PAGE) {
            return true;
        }
        if (fill.parts() != null) {
            for (float[] part : fill.parts()) {
                polygonWork += part.length / 2;
            }
            return insideCompound(fill.parts(), fill.evenOdd(), x, y);
        }
        polygonWork += fill.polygon().length / 2;
        return insidePolygon(fill.polygon(), x, y);
    }

    /** Remembers a painted shape, merging the oldest half into one box when there are too many. */
    void addFill(Fill fill) {
        if (fills.size() >= MAX_FILLS_PER_PAGE) {
            List<Fill> oldest = fills.subList(0, MAX_FILLS_PER_PAGE / 2);
            for (Fill old : oldest) {
                mergedCover = union(mergedCover, old.box());
                if (!old.coverOnly()) {
                    mergedBackground = union(mergedBackground, old.box());
                }
                polygonPointsStored = Math.max(0, polygonPointsStored - old.outlinePoints());
            }
            mergedFills += oldest.size();
            oldest.clear();
        }
        fills.add(fill);
    }

    /** The box around both; {@code box} may be null. */
    static float[] union(float[] box, float[] added) {
        if (box == null) {
            return added.clone();
        }
        return new float[] {Math.min(box[0], added[0]), Math.min(box[1], added[1]),
                Math.max(box[2], added[2]), Math.max(box[3], added[3])};
    }

    private static boolean contains(float[] box, float x, float y) {
        return box != null && x >= box[0] && x <= box[2] && y >= box[1] && y <= box[3];
    }

    /** Whether the point is painted by the subpaths filled together, by the even-odd or nonzero rule. */
    private static boolean insideCompound(float[][] parts, boolean evenOdd, float x, float y) {
        int crossings = 0;
        int winding = 0;
        for (float[] points : parts) {
            int n = points.length / 2;
            for (int i = 0, j = n - 1; i < n; j = i++) {
                float x1 = points[2 * j], y1 = points[2 * j + 1];
                float x2 = points[2 * i], y2 = points[2 * i + 1];
                if ((y1 > y) != (y2 > y) && x < (x2 - x1) * (y - y1) / (y2 - y1) + x1) {
                    crossings++;
                    winding += y2 > y1 ? 1 : -1;
                }
            }
        }
        return evenOdd ? crossings % 2 == 1 : winding != 0;
    }

    /** Even-odd ray casting over the outline given as x,y pairs. */
    private static boolean insidePolygon(float[] points, float x, float y) {
        boolean inside = false;
        int n = points.length / 2;
        for (int i = 0, j = n - 1; i < n; j = i++) {
            float xi = points[2 * i], yi = points[2 * i + 1];
            float xj = points[2 * j], yj = points[2 * j + 1];
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) {
                inside = !inside;
            }
        }
        return inside;
    }

    /** The colour of the latest filled rectangle under the glyph, if any was drawn before it. */
    float[] backgroundBehind(TextPosition tp) {
        if (fills.isEmpty()) { // merging always leaves the newest shapes here
            return null;
        }
        try {
            Matrix matrix = tp.getTextMatrix();
            PDRectangle crop = engine.getCurrentPage().getCropBox();
            // A point just inside the glyph's origin, lifted off the baseline
            float x = matrix.getTranslateX() + crop.getLowerLeftX() + 0.5f;
            float y = matrix.getTranslateY() + crop.getLowerLeftY() + 0.3f * GlyphGeometry.renderedSize(tp);
            for (int i = fills.size() - 1; i >= 0; i--) {
                Fill fill = fills.get(i);
                if (fill.coverOnly()) {
                    continue;
                }
                if (x >= fill.minX() && x <= fill.maxX() && y >= fill.minY() && y <= fill.maxY()) {
                    if (fill.parts() != null) {
                        if (polygonWork > MAX_POLYGON_WORK_PER_PAGE) {
                            return UNKNOWN_BACKGROUND;
                        }
                        for (float[] part : fill.parts()) {
                            polygonWork += part.length / 2;
                        }
                        if (insideCompound(fill.parts(), fill.evenOdd(), x, y)) {
                            return fill.rgb();
                        }
                        // In a hole: whatever is beneath shows through
                        continue;
                    }
                    if (fill.polygon() == null) {
                        return fill.rgb();
                    }
                    if (polygonWork > MAX_POLYGON_WORK_PER_PAGE) {
                        return UNKNOWN_BACKGROUND;
                    }
                    polygonWork += fill.polygon().length / 2;
                    if (insidePolygon(fill.polygon(), x, y)) {
                        return fill.rgb();
                    }
                }
            }
            if (contains(mergedBackground, x, y)) {
                return UNKNOWN_BACKGROUND;
            }
        } catch (Exception e) {
            // no background known
        }
        return null;
    }
}
