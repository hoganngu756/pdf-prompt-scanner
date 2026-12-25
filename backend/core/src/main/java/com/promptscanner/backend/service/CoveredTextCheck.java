package com.promptscanner.backend.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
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
 * The text reader only knows that an opaque-looking shape, image, glyph or
 * annotation was drawn later across where the text sits. Whether it hides the text depends on what
 * the reader can't follow: a clip that cuts the shape down, an image that is
 * transparent there, a blend mode. So each page with such text is drawn twice,
 * with and without that text: where a glyph shows, the two drawings differ;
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
    /** Share of a glyph's box that must hold ink for it to be readable; a letter fills a fifth or more. */
    private static final double MIN_MARKED_SHARE = 0.1;
    /** Drawings of one page for lines that lie on top of each other; the rest are left unchecked. */
    private static final int MAX_ROUNDS = 4;
    /** Share of a line's glyphs that must not show for the line to be hidden. */
    private static final double HIDDEN_SHARE = 0.8;

    /**
     * @param hidden    lines the cover really hides
     * @param unchecked lines not checked because time or the page cap ran out
     */
    record Result(List<HiddenTextReport.InvisibleLine> hidden,
                  List<HiddenTextReport.InvisibleLine> unchecked) {}

    private final PdfPreviewRenderer renderer;
    private final Duration timeLimit;
    private final int maxPages;

    /** @param maxPages 0 for no limit */
    CoveredTextCheck(PdfPreviewRenderer renderer, Duration timeLimit, int maxPages) {
        this.renderer = renderer;
        this.timeLimit = timeLimit;
        this.maxPages = maxPages;
    }

    Result check(PDDocument document, List<HiddenTextReport.InvisibleLine> lines) {
        List<HiddenTextReport.InvisibleLine> hidden = new ArrayList<>();
        List<HiddenTextReport.InvisibleLine> unchecked = new ArrayList<>();
        Map<Integer, List<HiddenTextReport.InvisibleLine>> byPage = new LinkedHashMap<>();
        for (HiddenTextReport.InvisibleLine line : lines) {
            byPage.computeIfAbsent(line.pageIndex(), k -> new ArrayList<>()).add(line);
        }
        OperatorBudget budget = new OperatorBudget(timeLimit);
        int pagesDrawn = 0;
        for (Map.Entry<Integer, List<HiddenTextReport.InvisibleLine>> page : byPage.entrySet()) {
            if ((maxPages > 0 && pagesDrawn >= maxPages) || budget.isOutOfTime()) {
                unchecked.addAll(page.getValue());
                continue;
            }
            pagesDrawn++;
            try {
                PdfPreviewRenderer.PageImage whole = renderer.renderForReading(
                        document, page.getKey(), DPI, MAX_PIXELS, budget);
                // Lines laid over each other are left out one at a time: together,
                // one that shows would make the one beneath it seem to
                List<List<HiddenTextReport.InvisibleLine>> rounds = apart(page.getValue());
                for (int i = 0; i < rounds.size(); i++) {
                    PdfPreviewRenderer.PageImage without = whole == null || i >= MAX_ROUNDS ? null
                            : renderer.renderWithout(document, page.getKey(), glyphsOf(rounds.get(i)),
                                    DPI, MAX_PIXELS, budget);
                    if (without == null) {
                        // Too big or too complex to draw: not cleared either
                        unchecked.addAll(rounds.get(i));
                        continue;
                    }
                    for (HiddenTextReport.InvisibleLine line : rounds.get(i)) {
                        if (isHidden(line, whole.image(), without.image(), whole.dpi() / 72f)) {
                            hidden.add(line);
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("Could not draw page {} to check covered text: {}", page.getKey() + 1, e.getMessage());
                page.getValue().stream().filter(line -> !hidden.contains(line) && !unchecked.contains(line))
                        .forEach(unchecked::add);
            }
        }
        return new Result(hidden, unchecked);
    }

    /** The lines in sets, no two in a set on top of each other. */
    private static List<List<HiddenTextReport.InvisibleLine>> apart(List<HiddenTextReport.InvisibleLine> lines) {
        List<List<HiddenTextReport.InvisibleLine>> rounds = new ArrayList<>();
        for (HiddenTextReport.InvisibleLine line : lines) {
            List<HiddenTextReport.InvisibleLine> round = rounds.stream()
                    .filter(others -> others.stream().noneMatch(other -> overlap(line, other)))
                    .findFirst().orElse(null);
            if (round == null) {
                round = new ArrayList<>();
                rounds.add(round);
            }
            round.add(line);
        }
        return rounds;
    }

    /** Whether the lines share more than the edge that closely set lines do. */
    private static boolean overlap(HiddenTextReport.InvisibleLine a, HiddenTextReport.InvisibleLine b) {
        PDRectangle p = a.drawn().box();
        PDRectangle q = b.drawn().box();
        float width = Math.min(p.getUpperRightX(), q.getUpperRightX()) - Math.max(p.getLowerLeftX(), q.getLowerLeftX());
        float height = Math.min(p.getUpperRightY(), q.getUpperRightY()) - Math.max(p.getLowerLeftY(), q.getLowerLeftY());
        return width > 0 && height > 0
                && width > 0.3f * Math.min(Math.min(p.getWidth(), p.getHeight()), Math.min(q.getWidth(), q.getHeight()))
                && height > 0.3f * Math.min(Math.min(p.getWidth(), p.getHeight()), Math.min(q.getWidth(), q.getHeight()));
    }

    private static PdfPreviewRenderer.GlyphSet glyphsOf(List<HiddenTextReport.InvisibleLine> lines) {
        PdfPreviewRenderer.GlyphSet glyphs = new PdfPreviewRenderer.GlyphSet();
        lines.forEach(line -> line.glyphs().forEach(glyphs::add));
        return glyphs;
    }

    /** True when most of the line's glyphs leave no mark on the drawn page. */
    private static boolean isHidden(HiddenTextReport.InvisibleLine line, BufferedImage with, BufferedImage without,
                                    float scale) {
        int inked = 0;
        int showing = 0;
        List<PDRectangle> boxes = line.drawn().glyphs();
        for (int i = 0; i < line.glyphs().size() && i < boxes.size(); i++) {
            String text = line.glyphs().get(i).text();
            if (text == null || text.isBlank()) {
                continue;
            }
            inked++;
            if (shows(boxes.get(i), with, without, scale)) {
                showing++;
            }
        }
        return inked > 0 && inked - showing >= inked * HIDDEN_SHARE;
    }

    /**
     * Whether the glyph marks its box on the drawn page, by more than the hair
     * that shows through where two covering shapes meet. The box is trimmed all round, so a visible neighbour's ink doesn't count for it.
     */
    private static boolean shows(PDRectangle box, BufferedImage with, BufferedImage without, float scale) {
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
        Raster b = without.getRaster();
        int marked = 0;
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                if (Math.abs(a.getSample(x, y, 0) - b.getSample(x, y, 0)) > INK_DIFFERENCE) {
                    marked++;
                }
            }
        }
        return marked > MIN_MARKED_SHARE * (x1 - x0) * (y1 - y0);
    }
}
