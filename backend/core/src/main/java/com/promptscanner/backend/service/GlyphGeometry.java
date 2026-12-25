package com.promptscanner.backend.service;

import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType3Font;
import org.apache.pdfbox.text.TextPosition;
import org.apache.pdfbox.util.Matrix;

import java.util.ArrayList;
import java.util.List;

/**
 * Where glyphs sit and how large they are, whichever way their line runs.
 *
 * Quads and origins are on the page, measured from the crop box's lower left,
 * as PDFBox gives the text matrix. {@link Drawn} is the same place in a drawing
 * of the page.
 */
final class GlyphGeometry {

    private GlyphGeometry() {}

    /**
     * Where text sits on the page as it is drawn, for comparing it with a
     * drawing of the page: the page's own rotation applied, from the top left,
     * in points. The other coordinates here follow the text's direction, which
     * is not where a turned line (a figure's axis label, a sideways table, a
     * page turned with /Rotate) appears in the drawing.
     *
     * @param box          around the whole line
     * @param lineHeight   the text's size, whichever way it runs
     * @param quarterTurns how far the line is turned anticlockwise in the
     *                     drawing, in quarter turns: 1 reads bottom to top
     * @param glyphs       around each glyph, in the order of the line's glyphs
     */
    record Drawn(PDRectangle box, float lineHeight, int quarterTurns, List<PDRectangle> glyphs) {}

    static Drawn drawnOf(List<TextPosition> textPositions, PDPage page) {
        PDRectangle crop = page.getCropBox();
        int rotation = ((page.getRotation() % 360) + 360) % 360;
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        float lineHeight = 0;
        int turns = 0;
        boolean turnsKnown = false;
        List<PDRectangle> boxes = new ArrayList<>(textPositions.size());
        for (TextPosition tp : textPositions) {
            float[] quad = glyphQuad(tp);
            float gMinX = Float.MAX_VALUE, gMinY = Float.MAX_VALUE, gMaxX = -Float.MAX_VALUE, gMaxY = -Float.MAX_VALUE;
            float[] drawn = new float[8];
            for (int i = 0; i < 8; i += 2) {
                float[] point = toDrawn(quad[i], quad[i + 1], crop.getWidth(), crop.getHeight(), rotation);
                drawn[i] = point[0];
                drawn[i + 1] = point[1];
                gMinX = Math.min(gMinX, point[0]);
                gMaxX = Math.max(gMaxX, point[0]);
                gMinY = Math.min(gMinY, point[1]);
                gMaxY = Math.max(gMaxY, point[1]);
            }
            boxes.add(new PDRectangle(gMinX, gMinY, gMaxX - gMinX, gMaxY - gMinY));
            minX = Math.min(minX, gMinX);
            maxX = Math.max(maxX, gMaxX);
            minY = Math.min(minY, gMinY);
            maxY = Math.max(maxY, gMaxY);
            lineHeight = Math.max(lineHeight, glyphHeight(tp) + BELOW_BASELINE);
            if (!turnsKnown && tp.getUnicode() != null && !tp.getUnicode().isBlank()) {
                // Corners 0 and 1 run along the baseline, in reading order
                float vx = drawn[2] - drawn[0];
                float vy = drawn[3] - drawn[1];
                if (Math.abs(vx) >= Math.abs(vy)) {
                    turns = vx >= 0 ? 0 : 2;
                } else {
                    turns = vy < 0 ? 1 : 3;
                }
                turnsKnown = true;
            }
        }
        if (textPositions.isEmpty()) {
            return new Drawn(new PDRectangle(), 0, 0, boxes);
        }
        if (rotation == 0 && turns == 0) {
            // Level text on an unturned page: the line's own box, as before, so
            // the comparisons that cleared ordinary documents are unchanged
            PDRectangle own = computeBoundingBox(textPositions);
            return new Drawn(own, own.getHeight(), 0, boxes);
        }
        return new Drawn(new PDRectangle(minX, minY, maxX - minX, maxY - minY), lineHeight, turns, boxes);
    }

    /** Room left below the baseline for descenders, as {@link #computeBoundingBox} leaves it. */
    private static final float BELOW_BASELINE = 2f;

    /** The middle of the glyph, whichever way it runs, from the crop box's lower left. */
    static float[] middleOf(TextPosition tp) {
        float[] quad = glyphQuad(tp);
        return new float[] {(quad[0] + quad[6]) / 2, (quad[1] + quad[7]) / 2};
    }

    /** The glyph's height above its baseline, as the text's own coordinates give it. */
    private static float glyphHeight(TextPosition tp) {
        float height = tp.getHeightDir();
        return height > 0 ? height : 0.7f * Math.max(renderedSize(tp), 0.1f);
    }

    /**
     * The glyph's outline on the page, from the crop box's lower left, as x,y
     * pairs: the two ends of its bottom edge, in reading order, then the two
     * corners above. Level text gets the box {@link #computeBoundingBox} gives
     * it, so a level line is looked for exactly where it always was.
     */
    static float[] glyphQuad(TextPosition tp) {
        Matrix m = tp.getTextMatrix();
        float[] along = alongOf(m);
        float[] up = upOf(m);
        float width = Math.max(SlantedText.widthOf(tp), 0.1f);
        float height = glyphHeight(tp);
        float x = m.getTranslateX() - up[0] * BELOW_BASELINE;
        float y = m.getTranslateY() - up[1] * BELOW_BASELINE;
        float rise = height + BELOW_BASELINE;
        return new float[] {
                x, y,
                x + along[0] * width, y + along[1] * width,
                x + up[0] * rise, y + up[1] * rise,
                x + along[0] * width + up[0] * rise, y + along[1] * width + up[1] * rise};
    }

    /** The direction the text runs in on the page, of length 1. */
    static float[] alongOf(Matrix m) {
        return unit(m.getScaleX(), m.getShearY(), 1, 0);
    }

    /** The direction its letters stand in, of length 1. */
    static float[] upOf(Matrix m) {
        float[] along = alongOf(m);
        return unit(m.getShearX(), m.getScaleY(), -along[1], along[0]);
    }

    private static float[] unit(float x, float y, float fallbackX, float fallbackY) {
        double length = Math.hypot(x, y);
        return length > 1e-6 ? new float[] {(float) (x / length), (float) (y / length)} : new float[] {fallbackX, fallbackY};
    }

    /**
     * A point on the page, from the crop box's lower left, to where it is drawn:
     * from the top left of the page as shown, after its clockwise rotation.
     */
    static float[] toDrawn(float x, float y, float width, float height, int rotation) {
        float fromTop = height - y;
        return switch (rotation) {
            case 90 -> new float[] {height - fromTop, x};
            case 180 -> new float[] {width - x, height - fromTop};
            case 270 -> new float[] {fromTop, width - x};
            default -> new float[] {x, fromTop};
        };
    }

    /**
     * The em height in points as drawn on the page.
     *
     * Not {@code getFontSizeInPt()}: that is rounded down to a whole number, so
     * anything under 1pt came out as 0, and it ignores the page's transformation
     * matrix, so shrinking text with {@code cm} hid its size while ordinary text
     * written as 1pt and scaled up looked tiny.
     */
    static float renderedSize(TextPosition tp) {
        float size = tp.getYScale();
        // A Type 3 font defines its own glyph units, so its nominal size says
        // little on its own; the glyph box in those units gives the real height.
        if (tp.getFont() instanceof PDType3Font type3) {
            float emHeight = type3.getBoundingBox().getHeight()
                    * Math.abs(type3.getFontMatrix().getScaleY());
            if (emHeight > 0) {
                size *= emHeight;
            }
        }
        return size;
    }

    private static PDRectangle computeBoundingBox(List<TextPosition> textPositions) {
        float minX = Float.MAX_VALUE;
        float minY = Float.MAX_VALUE;
        float maxX = Float.MIN_VALUE;
        float maxY = Float.MIN_VALUE;
        
        for (TextPosition tp : textPositions) {
            if (tp.getXDirAdj() < minX) minX = tp.getXDirAdj();
            if (tp.getYDirAdj() < minY) minY = tp.getYDirAdj() - tp.getHeightDir();
            if (tp.getXDirAdj() + tp.getWidthDirAdj() > maxX) maxX = tp.getXDirAdj() + tp.getWidthDirAdj();
            if (tp.getYDirAdj() > maxY) maxY = tp.getYDirAdj();
        }
        
        PDRectangle rect = new PDRectangle();
        rect.setLowerLeftX(minX);
        rect.setLowerLeftY(minY);
        rect.setUpperRightX(maxX);
        rect.setUpperRightY(maxY + 2);
        return rect;
    }
}
