package com.promptscanner.backend.service;

import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.text.TextPosition;
import org.apache.pdfbox.util.Matrix;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/** Which glyphs of a line are hidden, judged by where and how they are drawn, and what they say. */
final class HiddenGlyphs {

    private HiddenGlyphs() {}

    /** Text below this size is unreadable at normal zoom. */
    private static final float TINY_TEXT_PT = 3.0f;

    /**
     * Contiguous hidden characters needed to report a stretch inside an otherwise
     * visible line; shorter is a footnote marker or a stray glyph.
     */
    private static final int MIN_HIDDEN_RUN_CHARS = 5;

    /** Share of glyphs in a run that must be hidden before the run is reported. */
    private static final double HIDDEN_RUN_THRESHOLD = 0.8;

    static int wordsIn(String text) {
        int words = 0;
        for (String token : text.split("[\\s\\u00a0]+")) {
            if (token.codePoints().anyMatch(Character::isLetter)) {
                words++;
            }
        }
        return words;
    }

    /** True when a glyph starts before the one beside it is half drawn: two texts laid over each other. */
    static boolean overlaps(List<TextPosition> glyphs) {
        for (int i = 1; i < glyphs.size(); i++) {
            TextPosition previous = glyphs.get(i - 1);
            TextPosition glyph = glyphs.get(i);
            if (previous.getWidthDirAdj() > 0 && !glyph.getUnicode().isBlank() && !previous.getUnicode().isBlank()
                    && SlantedText.gapBetween(previous, glyph) < -0.5f * SlantedText.widthOf(previous)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The hidden glyphs of a line, less any that carry straight on from text the
     * reader can see: a table cell clips text too wide for it at its border, and
     * the reader sees it stop there, which is a layout slip, not hiding.
     */
    static Set<TextPosition> notRunningOn(List<TextPosition> line, Set<TextPosition> hidden) {
        Set<TextPosition> kept = Collections.newSetFromMap(new IdentityHashMap<>());
        TextPosition previous = null;
        boolean runningOn = false;
        for (TextPosition tp : line) {
            if (hidden.contains(tp)) {
                boolean continues = previous != null && (runningOn || !hidden.contains(previous))
                        && SlantedText.gapBetween(previous, tp)
                                <= 2 * Math.max(previous.getWidthOfSpace(), 1f);
                runningOn = continues;
                if (!continues) {
                    kept.add(tp);
                }
            } else {
                runningOn = false;
            }
            if (!tp.getUnicode().isBlank()) {
                previous = tp;
            }
        }
        return kept;
    }

    static final String OUTSIDE_PAGE = "text placed outside the visible page";

    /**
     * How far past the crop box the margin zone reaches. Printers' slug lines
     * (job names, proof stamps) and running headers placed a little off the
     * page live here: the IRS's own publications carry proof notes 60-120pt
     * above the page. Nothing a document legitimately shows lies further out.
     */
    static final float MARGIN_ZONE_PT = 144;

    /**
     * Glyphs drawn wholly outside the crop box, the part of the page a viewer
     * shows: off the paper altogether, or on it but cropped from view. An AI
     * reading the extracted text sees them; a person never does.
     *
     * Judged on the unrotated page, where PDFBox puts the glyph's origin relative
     * to the crop box, so page rotation does not matter. The origin must be a
     * full glyph size past an edge, which holds whichever way the text runs.
     *
     * Beyond the margin zone every glyph counts. Within it, text counts only
     * when it reads as an instruction, as metadata is judged, since publishing
     * tools put ordinary notes there. Either way the text still reaches the
     * rules and the AI analysis.
     *
     * Not counted: a line that carries straight on across the right edge from
     * text the reader can see. Its cut-off end is a layout slip, visible as a
     * sentence that stops at the edge, not text placed out of sight.
     */
    static Set<TextPosition> outsideVisiblePage(List<TextPosition> line, PDPage page) {
        Set<TextPosition> outside = Collections.newSetFromMap(new IdentityHashMap<>());
        PDRectangle crop;
        try {
            crop = page.getCropBox();
        } catch (Exception e) {
            return outside;
        }
        // A set by identity, so checking a glyph is constant time on a long line
        Set<TextPosition> inMarginZone = Collections.newSetFromMap(new IdentityHashMap<>());
        List<TextPosition> marginZoneInOrder = new ArrayList<>();
        TextPosition previous = null;
        boolean runningOn = false;
        for (TextPosition tp : line) {
            Matrix m = tp.getTextMatrix();
            float x = m.getTranslateX();
            float y = m.getTranslateY();
            float margin = Math.max(GlyphGeometry.renderedSize(tp), tp.getWidthDirAdj());
            float pastRight = x - margin - crop.getWidth();
            // How far beyond the nearest edge the glyph sits; positive means outside
            float beyond = Math.max(Math.max(-(x + margin), pastRight),
                    Math.max(-(y + margin), y - margin - crop.getHeight()));
            if (beyond > 0 && pastRight > 0 && previous != null && (runningOn || !outside.contains(previous))
                    && !inMarginZone.contains(previous)
                    && SlantedText.gapBetween(previous, tp)
                            <= 2 * Math.max(previous.getWidthOfSpace(), 1f)) {
                runningOn = true;
            } else {
                runningOn = false;
                if (beyond > MARGIN_ZONE_PT) {
                    outside.add(tp);
                } else if (beyond > 0) {
                    inMarginZone.add(tp);
                    marginZoneInOrder.add(tp);
                }
            }
            if (!tp.getUnicode().isBlank()) {
                previous = tp;
            }
        }
        if (!inMarginZone.isEmpty() && PdfStructureScanner.looksInstructional(textOf(List.of(marginZoneInOrder)))) {
            outside.addAll(inMarginZone);
        }
        return outside;
    }

    static final String SQUASHED = "text squashed to a sliver";

    /**
     * Letters drawn at under a fifth of their width (horizontal scaling, or a
     * matrix stretched one way) pile onto each other into a smudge a reader
     * can't make out. Condensed type for a table column stays well above that.
     */
    private static final float SQUASHED_WIDTH_RATIO = 0.2f;

    static boolean isSquashed(TextPosition tp) {
        float height = Math.abs(tp.getYScale());
        // Text too short to read is reported as tiny instead
        if (height <= 0 || isTiny(tp)) {
            return false;
        }
        return Math.abs(tp.getXScale()) / height < SQUASHED_WIDTH_RATIO;
    }

    static boolean isTiny(TextPosition tp) {
        return GlyphGeometry.renderedSize(tp) < TINY_TEXT_PT;
    }

    /**
     * Unbroken stretches of hidden glyphs long enough to carry an instruction.
     *
     * A share-of-the-line rule alone misses a hidden payload tacked onto a long
     * visible line, and "any hidden glyph" fires on a footnote marker. Requiring
     * a contiguous run of several characters separates the two. Whitespace
     * glyphs neither count towards a run nor break it, since hidden words are
     * still separated by spaces.
     */
    static List<List<TextPosition>> hiddenRuns(List<TextPosition> textPositions,
                                                        Predicate<TextPosition> hidden) {
        return hiddenRuns(textPositions, hidden, MIN_HIDDEN_RUN_CHARS);
    }

    static List<List<TextPosition>> hiddenRuns(List<TextPosition> textPositions,
                                                        Predicate<TextPosition> hidden, int minChars) {
        List<List<TextPosition>> runs = new ArrayList<>();
        List<TextPosition> current = new ArrayList<>();
        int visible = 0;
        for (TextPosition tp : textPositions) {
            String unicode = tp.getUnicode();
            if (unicode == null || unicode.isBlank()) {
                continue;
            }
            if (hidden.test(tp)) {
                current.add(tp);
                visible++;
            } else {
                if (visible >= minChars) {
                    runs.add(current);
                }
                current = new ArrayList<>();
                visible = 0;
            }
        }
        if (visible >= minChars) {
            runs.add(current);
        }
        return runs;
    }

    /** The text of the runs, with runs separated so they don't read as one word. */
    static String textOf(List<List<TextPosition>> runs) {
        StringBuilder out = new StringBuilder();
        for (List<TextPosition> run : runs) {
            if (!out.isEmpty()) {
                out.append(" … ");
            }
            TextPosition previous = null;
            for (TextPosition tp : run) {
                // Glyph positions carry no spaces of their own; restore a word
                // break wherever there is a visible gap between glyphs.
                if (previous != null && SlantedText.gapBetween(previous, tp)
                        > previous.getWidthOfSpace() * 0.5f) {
                    out.append(' ');
                }
                out.append(tp.getUnicode());
                previous = tp;
            }
        }
        return out.toString().trim();
    }

    /**
     * True when enough glyphs in the run carry a property that a stray character
     * or two shouldn't trigger the finding on its own.
     */
    static boolean majorityOf(List<TextPosition> textPositions, Predicate<TextPosition> hidden) {
        if (textPositions.isEmpty()) {
            return false;
        }
        int count = 0;
        for (TextPosition tp : textPositions) {
            if (hidden.test(tp)) {
                count++;
            }
        }
        return count >= textPositions.size() * HIDDEN_RUN_THRESHOLD;
    }
}
