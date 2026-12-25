package com.promptscanner.backend.service;

import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.text.TextPosition;
import org.apache.pdfbox.util.Matrix;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What the preview marks on each page: areas to highlight, and unseen text to
 * draw again where the reader can see it.
 */
final class PageMarks {

    private final Map<Integer, List<RevealedGlyph>> revealedPerPage = new HashMap<>();

    /** Each redrawn glyph costs operators against the preview's budget. */
    private static final int MAX_REVEALED_PER_PAGE = 5_000;
    private final Map<Integer, List<Highlight>> highlightsPerPage = new HashMap<>();

    /** Ceiling on highlight rectangles per page, which also bounds the drawn overlay. */
    static final int MAX_HIGHLIGHTS_PER_PAGE = 500;

    /**
     * An unseen glyph (white, invisible or transparent) the preview redraws in
     * black, so the reader can see what the highlight is covering. In the page's
     * own coordinates, like {@link Highlight}.
     *
     * @param along the direction the text runs in
     * @param up    the direction its letters stand in
     * @param code  the character's code in its font, which with its place tells
     *              it from every other glyph drawn on the page
     */
    record RevealedGlyph(float x, float y, float[] along, float[] up, float width, float size, String text,
                         int code) {}

    static RevealedGlyph revealedGlyph(TextPosition tp, PDPage page) {
        PDRectangle crop = page.getCropBox();
        Matrix m = tp.getTextMatrix();
        return new RevealedGlyph(m.getTranslateX() + crop.getLowerLeftX(), m.getTranslateY() + crop.getLowerLeftY(),
                GlyphGeometry.alongOf(m), GlyphGeometry.upOf(m), SlantedText.widthOf(tp),
                GlyphGeometry.renderedSize(tp), tp.getUnicode(),
                tp.getCharacterCodes().length > 0 ? tp.getCharacterCodes()[0] : -1);
    }

    /**
     * An area to mark in the page's own coordinates, which is where the preview
     * draws it: the page's crop and rotation then apply to it as they do to the
     * text. Four corners rather than a box, so the mark on slanted text slants.
     *
     * @param corners x,y pairs in order around the area
     */
    record Highlight(float[] corners) {
        static Highlight of(PDRectangle box) {
            return new Highlight(new float[] {
                    box.getLowerLeftX(), box.getLowerLeftY(), box.getUpperRightX(), box.getLowerLeftY(),
                    box.getUpperRightX(), box.getUpperRightY(), box.getLowerLeftX(), box.getUpperRightY()});
        }

        boolean isFinite() {
            for (float value : corners) {
                if (!Float.isFinite(value)) {
                    return false;
                }
            }
            return true;
        }
    }

    /** Around the glyphs, squared to the direction the first of them runs in. */
    static Highlight highlightOf(List<TextPosition> glyphs, PDPage page) {
        TextPosition first = glyphs.stream()
                .filter(tp -> tp.getUnicode() != null && !tp.getUnicode().isBlank())
                .findFirst().orElse(glyphs.isEmpty() ? null : glyphs.get(0));
        if (first == null) {
            return new Highlight(new float[8]);
        }
        float[] along = GlyphGeometry.alongOf(first.getTextMatrix());
        float[] across = {-along[1], along[0]};
        float from = Float.MAX_VALUE, to = -Float.MAX_VALUE, bottom = Float.MAX_VALUE, top = -Float.MAX_VALUE;
        for (TextPosition tp : glyphs) {
            float[] quad = GlyphGeometry.glyphQuad(tp);
            for (int i = 0; i < quad.length; i += 2) {
                float a = quad[i] * along[0] + quad[i + 1] * along[1];
                float b = quad[i] * across[0] + quad[i + 1] * across[1];
                from = Math.min(from, a);
                to = Math.max(to, a);
                bottom = Math.min(bottom, b);
                top = Math.max(top, b);
            }
        }
        PDRectangle crop = page.getCropBox();
        float[] corners = new float[8];
        float[][] ends = {{from, bottom}, {to, bottom}, {to, top}, {from, top}};
        for (int i = 0; i < 4; i++) {
            corners[2 * i] = ends[i][0] * along[0] + ends[i][1] * across[0] + crop.getLowerLeftX();
            corners[2 * i + 1] = ends[i][0] * along[1] + ends[i][1] * across[1] + crop.getLowerLeftY();
        }
        return new Highlight(corners);
    }

    void addRevealed(int pageIndex, RevealedGlyph glyph) {
        List<RevealedGlyph> glyphs = revealedPerPage.computeIfAbsent(pageIndex, k -> new ArrayList<>());
        if (glyphs.size() < MAX_REVEALED_PER_PAGE && Float.isFinite(glyph.x()) && Float.isFinite(glyph.y())) {
            glyphs.add(glyph);
        }
    }

    /** Bounds the areas held per page, and with them the overlay drawn onto it. */
    void addHighlight(int pageIndex, Highlight highlight) {
        // The page is listed even so: it is what gets a preview
        List<Highlight> highlights = highlightsPerPage.computeIfAbsent(pageIndex, k -> new ArrayList<>());
        if (highlights.size() < MAX_HIGHLIGHTS_PER_PAGE && highlight.isFinite()) {
            highlights.add(highlight);
        }
    }

    Map<Integer, List<Highlight>> getHighlightsPerPage() {
        return highlightsPerPage;
    }

    Map<Integer, List<RevealedGlyph>> getRevealedPerPage() {
        return revealedPerPage;
    }
}
