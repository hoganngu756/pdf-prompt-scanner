package com.promptscanner.backend.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.image.BufferedImage;
import java.awt.image.Raster;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Decides which lines of text with something painted over them are really
 * hidden by it.
 *
 * The text reader only knows that an opaque-looking shape or image was drawn
 * later across where the text sits. Whether it hides the text depends on what
 * the reader can't follow: a clip that cuts the shape down, an image that is
 * transparent there, a blend mode. So each page with such text is drawn twice,
 * with and without its text: where a glyph shows, the two drawings differ;
 * where it is covered, they are the same.
 *
 * Only lines found hidden go on to be reported, and they are first compared
 * with what the page shows, as invisible text is: some scans put their text
 * layer beneath the page image, and that text is a copy, not a secret.
 */
final class CoveredTextCheck {

    private static final Logger log = LoggerFactory.getLogger(CoveredTextCheck.class);

    /** Pages drawn; covered text on later pages is left unchecked. */
    static final int MAX_PAGES = 10;
    static final Duration TIME_LIMIT = Duration.ofSeconds(15);
    /** Enough for a glyph of ordinary size to cover a few pixels; tiny text is judged separately. */
    private static final float DPI = 100f;
    private static final double MAX_PIXELS = 4_000_000d;
    /** Grey levels two drawings must differ by for a pixel to count as ink. */
    private static final int INK_DIFFERENCE = 24;
    /** Share of a line's glyphs that must not show for the line to be hidden. */
    private static final double HIDDEN_SHARE = 0.8;

    /**
     * @param hidden    lines the cover really hides
     * @param unchecked lines not checked because time or the page cap ran out
     */
    record Result(List<HighlightingTextStripper.InvisibleLine> hidden,
                  List<HighlightingTextStripper.InvisibleLine> unchecked) {}

    private final PdfPreviewRenderer renderer;
    private final Duration timeLimit;
    private final int maxPages;

    /** @param maxPages 0 for no limit */
    CoveredTextCheck(PdfPreviewRenderer renderer, Duration timeLimit, int maxPages) {
        this.renderer = renderer;
        this.timeLimit = timeLimit;
        this.maxPages = maxPages;
    }

    Result check(PDDocument document, List<HighlightingTextStripper.InvisibleLine> lines) {
        List<HighlightingTextStripper.InvisibleLine> hidden = new ArrayList<>();
        List<HighlightingTextStripper.InvisibleLine> unchecked = new ArrayList<>();
        Map<Integer, List<HighlightingTextStripper.InvisibleLine>> byPage = new LinkedHashMap<>();
        for (HighlightingTextStripper.InvisibleLine line : lines) {
            byPage.computeIfAbsent(line.pageIndex(), k -> new ArrayList<>()).add(line);
        }
        OperatorBudget budget = new OperatorBudget(timeLimit);
        int pagesDrawn = 0;
        for (Map.Entry<Integer, List<HighlightingTextStripper.InvisibleLine>> page : byPage.entrySet()) {
            if ((maxPages > 0 && pagesDrawn >= maxPages) || budget.isOutOfTime()) {
                unchecked.addAll(page.getValue());
                continue;
            }
            pagesDrawn++;
            try {
                PdfPreviewRenderer.TextInk ink =
                        renderer.renderTextInk(document, page.getKey(), DPI, MAX_PIXELS, budget);
                if (ink == null) {
                    // Too big or too complex to draw: not cleared either
                    unchecked.addAll(page.getValue());
                    continue;
                }
                float scale = ink.dpi() / 72f;
                for (HighlightingTextStripper.InvisibleLine line : page.getValue()) {
                    if (isHidden(line, ink, scale)) {
                        hidden.add(line);
                    }
                }
            } catch (Exception e) {
                log.warn("Could not draw page {} to check covered text: {}", page.getKey() + 1, e.getMessage());
                unchecked.addAll(page.getValue());
            }
        }
        return new Result(hidden, unchecked);
    }

    /** True when most of the line's glyphs leave no mark on the drawn page. */
    static boolean isHidden(HighlightingTextStripper.InvisibleLine line, PdfPreviewRenderer.TextInk ink,
                            float scale) {
        int inked = 0;
        int showing = 0;
        List<org.apache.pdfbox.pdmodel.common.PDRectangle> boxes = line.drawn().glyphs();
        for (int i = 0; i < line.glyphs().size() && i < boxes.size(); i++) {
            String text = line.glyphs().get(i).text();
            if (text == null || text.isBlank()) {
                continue;
            }
            inked++;
            if (shows(boxes.get(i), ink, scale)) {
                showing++;
            }
        }
        return inked > 0 && inked - showing >= inked * HIDDEN_SHARE;
    }

    /**
     * Whether the glyph changes any pixel of its box on the drawn page. The box
     * is trimmed all round, so a visible neighbour's ink doesn't count for it.
     */
    private static boolean shows(org.apache.pdfbox.pdmodel.common.PDRectangle box, PdfPreviewRenderer.TextInk ink,
                                 float scale) {
        BufferedImage with = ink.withText();
        float trimX = box.getWidth() * 0.15f;
        float trimY = box.getHeight() * 0.15f;
        int left = Math.round((box.getLowerLeftX() + trimX) * scale);
        int right = Math.max(left + 1, Math.round((box.getUpperRightX() - trimX) * scale));
        int top = Math.round((box.getLowerLeftY() + trimY) * scale);
        int bottom = Math.max(top + 1, Math.round((box.getUpperRightY() - trimY) * scale));
        int x0 = Math.max(0, left);
        int x1 = Math.min(with.getWidth(), right);
        int y0 = Math.max(0, top);
        int y1 = Math.min(with.getHeight(), bottom);
        // Mostly off the drawn page: out of view, which the off-page check
        // judges, not covered. Clamped to the edge, its box would be a sliver
        // with no ink in it.
        if (x1 <= x0 || y1 <= y0
                || (long) (x1 - x0) * (y1 - y0) * 2 < (long) (right - left) * (bottom - top)) {
            return true;
        }
        Raster a = with.getRaster();
        Raster b = ink.withoutText().getRaster();
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                if (Math.abs(a.getSample(x, y, 0) - b.getSample(x, y, 0)) > INK_DIFFERENCE) {
                    return true;
                }
            }
        }
        return false;
    }
}
