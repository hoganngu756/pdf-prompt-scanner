package com.promptscanner.backend.service;

import org.apache.pdfbox.contentstream.PDFStreamEngine;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.text.TextPosition;
import org.apache.pdfbox.util.Matrix;

import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.util.ArrayDeque;

/** Finds glyphs that are drawn on the page but cut away before they show. */
final class ClippedText {

    private final PDFStreamEngine engine;

    /** The bounding box, on the page, of each form XObject being drawn, innermost last. */
    private final ArrayDeque<Rectangle2D> formBoxes = new ArrayDeque<>();

    ClippedText(PDFStreamEngine engine) {
        this.engine = engine;
    }

    void startPage() {
        formBoxes.clear();
    }

    /**
     * Records where a figure's bounding box lies on the page while it is drawn;
     * run the result when it ends.
     *
     * A form XObject is cropped to its box. Papers paste in a whole slide and
     * crop it to one diagram, leaving the slide's other labels in the file but
     * out of view, so text cut away this way is judged like the page's margin
     * zone: only an instruction counts.
     */
    Runnable enterForm(PDFormXObject form) {
        Rectangle2D box = boxOnPage(form.getBBox(), form.getMatrix());
        if (box == null) {
            return () -> {};
        }
        formBoxes.addLast(box);
        return formBoxes::removeLast;
    }

    /**
     * A glyph on the page but wholly outside the clipping area: the PDF draws
     * it, then paints none of it. Only rectangular clips are followed, kept as
     * their outer box, so a glyph counted here is certainly unpainted. Text off
     * the page altogether is left to the off-page rule and its margin zone.
     */
    boolean isClippedAway(TextPosition tp) {
        try {
            Rectangle2D visible = engine.getGraphicsState().getCurrentClippingPath().getBounds2D();
            PDRectangle crop = engine.getCurrentPage().getCropBox();
            Rectangle2D glyph = glyphBox(tp);
            boolean onPage = glyph.intersects(crop.getLowerLeftX(), crop.getLowerLeftY(),
                    crop.getWidth(), crop.getHeight());
            return onPage && !visible.intersects(glyph);
        } catch (Exception e) {
            return false;
        }
    }

    /** A form's box in page coordinates, through its own matrix and the current one. */
    private Rectangle2D boxOnPage(PDRectangle bbox, Matrix formMatrix) {
        if (bbox == null) {
            return null;
        }
        Matrix toPage = Matrix.concatenate(
                engine.getGraphicsState().getCurrentTransformationMatrix(), formMatrix);
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (float[] corner : new float[][] {{bbox.getLowerLeftX(), bbox.getLowerLeftY()},
                {bbox.getUpperRightX(), bbox.getLowerLeftY()}, {bbox.getLowerLeftX(), bbox.getUpperRightY()},
                {bbox.getUpperRightX(), bbox.getUpperRightY()}}) {
            Point2D.Float point = toPage.transformPoint(corner[0], corner[1]);
            minX = Math.min(minX, point.x);
            maxX = Math.max(maxX, point.x);
            minY = Math.min(minY, point.y);
            maxY = Math.max(maxY, point.y);
        }
        return new Rectangle2D.Float(minX, minY, maxX - minX, maxY - minY);
    }

    /** True when a glyph lies wholly outside the box of a figure being drawn. */
    boolean outsideAFormBox(TextPosition tp) {
        if (formBoxes.isEmpty()) {
            return false;
        }
        Rectangle2D glyph = glyphBox(tp);
        for (Rectangle2D box : formBoxes) {
            if (!box.intersects(glyph)) {
                return true;
            }
        }
        return false;
    }

    /** A box a glyph size around its origin on the page, whichever way the text runs. */
    private Rectangle2D glyphBox(TextPosition tp) {
        PDRectangle crop = engine.getCurrentPage().getCropBox();
        Matrix m = tp.getTextMatrix();
        float x = m.getTranslateX() + crop.getLowerLeftX();
        float y = m.getTranslateY() + crop.getLowerLeftY();
        float size = Math.max(GlyphGeometry.renderedSize(tp), tp.getWidthDirAdj());
        return new Rectangle2D.Float(x - size, y - size, 2 * size, 2 * size);
    }
}
