package com.promptscanner.backend.service;

import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.pdmodel.graphics.color.PDColor;
import org.apache.pdfbox.pdmodel.graphics.color.PDColorSpace;
import org.apache.pdfbox.pdmodel.graphics.shading.PDShading;

import java.awt.image.BufferedImage;
import java.awt.image.WritableRaster;
import java.io.IOException;

/**
 * A shading's colour space that looks at the clock as it is used.
 *
 * One operator can fill a page with a shading, and PDFBox works out the colour of
 * each pixel, or of each triangle's pixels, before it returns: a 1 KB file kept
 * it busy for many minutes. The one thing it always does for each colour is turn
 * it into RGB, so that is where to stop it.
 */
final class TimedColorSpace extends PDColorSpace {

    private final PDColorSpace colours;
    private final OperatorBudget budget;

    private TimedColorSpace(PDColorSpace colours, OperatorBudget budget) {
        this.colours = colours;
        this.budget = budget;
    }

    /**
     * Makes painting the shading stop when the budget runs out. PDFBox keeps
     * shadings for the next time they are drawn, so one that already had a
     * budget is given this one instead.
     */
    static void limit(PDShading shading, OperatorBudget budget) throws IOException {
        PDColorSpace current = shading.getColorSpace();
        if (current != null) {
            shading.setColorSpace(new TimedColorSpace(
                    current instanceof TimedColorSpace timed ? timed.colours : current, budget));
        }
    }

    @Override
    public float[] toRGB(float[] value) throws IOException {
        budget.chargeColour();
        return colours.toRGB(value);
    }

    @Override
    public COSBase getCOSObject() {
        return colours.getCOSObject();
    }

    @Override
    public String getName() {
        return colours.getName();
    }

    @Override
    public int getNumberOfComponents() {
        return colours.getNumberOfComponents();
    }

    @Override
    public float[] getDefaultDecode(int bitsPerComponent) {
        return colours.getDefaultDecode(bitsPerComponent);
    }

    @Override
    public PDColor getInitialColor() {
        return colours.getInitialColor();
    }

    @Override
    public BufferedImage toRGBImage(WritableRaster raster) throws IOException {
        return colours.toRGBImage(raster);
    }

    @Override
    public BufferedImage toRawImage(WritableRaster raster) throws IOException {
        return colours.toRawImage(raster);
    }
}
