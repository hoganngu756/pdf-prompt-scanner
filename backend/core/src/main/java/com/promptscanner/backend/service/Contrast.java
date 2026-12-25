package com.promptscanner.backend.service;

import org.apache.pdfbox.pdmodel.graphics.color.PDColor;
import org.apache.pdfbox.pdmodel.graphics.state.PDGraphicsState;

/** Colours, and how well one reads on another. */
final class Contrast {

    private Contrast() {}

    /**
     * Text this close to white is treated as hidden on a white page. 1.25 is about
     * #E6E6E6: text with less contrast than that cannot be read, while the
     * lightest ordinary greys (#CCCCCC, ratio 1.6) stay unflagged.
     */
    static final float UNREADABLE = 1.25f;

    /** The current fill colour as RGB, or null when it cannot be worked out (patterns, say). */
    static float[] ofFill(PDGraphicsState state) {
        PDColor color = state.getNonStrokingColor();
        if (color != null && color.getColorSpace() != null) {
            try {
                float[] rgb = color.getColorSpace().toRGB(color.getComponents());
                return rgb != null && rgb.length >= 3 ? rgb : null;
            } catch (Exception e) {
                // an unreadable colour is treated as unknown
            }
        }
        return null;
    }

    static final float[] WHITE_PAGE = {1f, 1f, 1f};

    /** Background that reads as the white page: no shape, or one as pale as the text threshold. */
    static boolean isPageColoured(float[] background) {
        return background != null && between(background, WHITE_PAGE) >= UNREADABLE;
    }

    /**
     * WCAG contrast ratio of a colour against white, 1 (identical) to 21 (black).
     * Pure white is only the obvious way to hide text on a white page: #F5F5F5 or
     * a pale yellow is just as unreadable and was missed by a fixed cut-off at 0.97
     * on each channel. Judging by contrast also covers coloured near-whites.
     */
    static float againstWhite(float[] rgb) {
        return between(rgb, WHITE_PAGE);
    }

    /** WCAG contrast ratio between two colours, 1 (identical) to 21. */
    static float between(float[] a, float[] b) {
        double la = luminance(a);
        double lb = luminance(b);
        return (float) ((Math.max(la, lb) + 0.05) / (Math.min(la, lb) + 0.05));
    }

    private static double luminance(float[] rgb) {
        return 0.2126 * linear(rgb[0]) + 0.7152 * linear(rgb[1]) + 0.0722 * linear(rgb[2]);
    }

    private static double linear(float channel) {
        double c = Math.max(0, Math.min(1, channel));
        return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }
}
