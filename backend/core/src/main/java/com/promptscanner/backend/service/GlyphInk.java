package com.promptscanner.backend.service;

import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType3Font;
import org.apache.pdfbox.pdmodel.font.PDVectorFont;
import org.apache.pdfbox.text.TextPosition;
import org.apache.pdfbox.util.Matrix;

import java.awt.Shape;
import java.awt.geom.AffineTransform;
import java.awt.geom.Rectangle2D;
import java.io.IOException;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The box around what a glyph paints. Taken from its outline, not from the
 * width the font states, as a font can state any width for a glyph of any size.
 */
final class GlyphInk {

    /** Finds what a Type 3 glyph paints, which takes running its drawing instructions. */
    @FunctionalInterface
    interface Type3Reader {
        /** @return the box in the glyph's own units, or null when it paints nothing */
        Rectangle2D inkOf(PDType3Font font, int code) throws IOException;
    }

    /** What stands for a glyph that could not be read: anywhere on any page. */
    private static final Rectangle2D UNKNOWN = new Rectangle2D.Float(-1e6f, -1e6f, 2e6f, 2e6f);

    private final Type3Reader type3Reader;
    /** By font and character code; empty for a glyph that paints nothing. */
    private final Map<PDFont, Map<Integer, Optional<Rectangle2D>>> known = new IdentityHashMap<>();

    GlyphInk(Type3Reader type3Reader) {
        this.type3Reader = type3Reader;
    }

    /** Lets go of the fonts, which would otherwise be held until the whole document is read. */
    void startPage() {
        known.clear();
    }

    /**
     * The box on the page, from the crop box's lower left, turned as the glyph is:
     * an upright box around a slanted letter takes in its neighbours. Null when
     * the glyph paints nothing.
     */
    Shape boxOf(TextPosition tp) {
        int[] codes = tp.getCharacterCodes();
        if (codes == null || codes.length == 0) {
            return null;
        }
        Map<Integer, Optional<Rectangle2D>> ofFont = known.computeIfAbsent(tp.getFont(), k -> new HashMap<>());
        Optional<Rectangle2D> ink = ofFont.get(codes[0]);
        if (ink == null) {
            ink = Optional.ofNullable(read(tp.getFont(), codes[0]));
            ofFont.put(codes[0], ink);
        }
        if (ink.isEmpty()) {
            return null;
        }
        if (ink.get() == UNKNOWN) {
            return UNKNOWN;
        }
        AffineTransform toPage = tp.getTextMatrix().createAffineTransform();
        return toPage.createTransformedShape(ink.get());
    }

    /** In text space, where 1 is the font size. */
    private Rectangle2D read(PDFont font, int code) {
        try {
            Rectangle2D ink;
            if (font instanceof PDType3Font type3) {
                ink = type3Reader.inkOf(type3, code);
            } else if (font instanceof PDVectorFont vector) {
                ink = vector.getNormalizedPath(code).getBounds2D();
                // A substitute for a font that isn't embedded is stretched to the stated width
                if (!ink.isEmpty() && !font.isEmbedded()) {
                    ink = ink.createUnion(new Rectangle2D.Double(0, ink.getY(), font.getWidth(code), ink.getHeight()));
                }
            } else {
                return UNKNOWN;
            }
            if (ink == null || ink.isEmpty()) {
                return null;
            }
            Matrix toText = font.getFontMatrix();
            return toText.createAffineTransform().createTransformedShape(ink).getBounds2D();
        } catch (IOException | RuntimeException e) {
            if (e instanceof OperatorBudget.Exceeded exceeded) {
                throw exceeded;
            }
            return UNKNOWN;
        }
    }
}
