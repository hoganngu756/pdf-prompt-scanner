package com.promptscanner.backend.service;

import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType3Font;
import com.promptscanner.backend.dto.Finding;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingColor;
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingColorSpace;
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingDeviceCMYKColor;
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingDeviceGrayColor;
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingDeviceRGBColor;
import org.apache.pdfbox.pdmodel.graphics.state.RenderingMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.StringWriter;
import java.time.Duration;
import com.promptscanner.backend.util.TextNormalizer;
import java.util.BitSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.*;
import java.util.function.Predicate;

public class HighlightingTextStripper extends PDFTextStripper {

    private static final Logger log = LoggerFactory.getLogger(HighlightingTextStripper.class);

    private final List<Pattern> highlightPatterns;
    private final Map<Integer, List<RevealedGlyph>> revealedPerPage = new HashMap<>();
    /** Each redrawn glyph costs operators against the preview's budget. */
    private static final int MAX_REVEALED_PER_PAGE = 5_000;
    private final StringBuilder pageText = new StringBuilder();
    private final List<TextPosition> pageGlyphs = new ArrayList<>();
    private final List<Finding> visualObfuscationFindings = new ArrayList<>();
    private final Map<Integer, List<PDRectangle>> highlightsPerPage = new HashMap<>();
    private final Map<TextPosition, float[]> characterColors = new java.util.IdentityHashMap<>();
    /** Glyphs painted with a rendering mode that draws nothing (Tr 3 / Tr 7). */
    private final Set<TextPosition> invisibleModeGlyphs =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** Glyphs painted with an effectively transparent fill alpha. */
    private final Set<TextPosition> transparentGlyphs =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private int currentPageIndex = 0;

    /** Fill alpha at or below this is invisible to a reader but still extractable. */
    private static final float TRANSPARENT_ALPHA = 0.05f;
    /** Text below this size is unreadable at normal zoom. */
    private static final float TINY_TEXT_PT = 3.0f;
    /**
     * Text this close to white is treated as hidden on a white page. 1.25 is about
     * #E6E6E6: text with less contrast than that cannot be read, while the
     * lightest ordinary greys (#CCCCCC, ratio 1.6) stay unflagged.
     */
    private static final float MAX_CONTRAST_AGAINST_WHITE = 1.25f;
    /**
     * Contiguous hidden characters needed to report a stretch inside an otherwise
     * visible line; shorter is a footnote marker or a stray glyph.
     */
    private static final int MIN_HIDDEN_RUN_CHARS = 5;
    /** Share of glyphs in a run that must be hidden before the run is reported. */
    private static final double HIDDEN_RUN_THRESHOLD = 0.8;

    /**
     * Ceiling on glyphs whose paint state is retained for one page.
     *
     * PDFTextStripper deliberately discards glyphs drawn on top of already-painted
     * ones; this subclass keeps every one it is handed, so without a ceiling a
     * single page is unbounded. Deflate compresses a repeated "draw at the same
     * coordinates" run about 330:1, which turned a 7.6 KB upload into an
     * OutOfMemoryError on a 128 MB heap -- and OOM is an Error, so it unwinds past
     * every catch in the request path and takes the instance with it.
     */
    private static final int MAX_TRACKED_GLYPHS_PER_PAGE = 200_000;

    /** Ceiling on reported hidden-text runs, mirroring PdfStructureScanner's caps. */
    private static final int MAX_VISUAL_FINDINGS = 200;
    /** Findings are display strings; the quoted run is trimmed to keep them bounded. */
    private static final int MAX_FINDING_TEXT_CHARS = 500;
    /** Ceiling on highlight rectangles per page, which also bounds the drawn overlay. */
    private static final int MAX_HIGHLIGHTS_PER_PAGE = 500;

    private int trackedGlyphs = 0;
    private boolean glyphCapReported = false;

    /** Time allowed for extracting the whole document. */
    private static final Duration TIME_LIMIT = Duration.ofSeconds(15);

    private final OperatorBudget budget;
    private int incompletePages = 0;
    private final Map<Integer, Integer> pageStarts = new LinkedHashMap<>();

    public HighlightingTextStripper(List<Pattern> highlightPatterns) throws IOException {
        this(highlightPatterns, new OperatorBudget(TIME_LIMIT));
    }

    HighlightingTextStripper(List<Pattern> highlightPatterns, OperatorBudget budget) throws IOException {
        this.highlightPatterns = highlightPatterns;
        this.budget = budget;
        addOperator(new SetNonStrokingColor(this));
        addOperator(new SetNonStrokingColorSpace(this));
        addOperator(new SetNonStrokingDeviceCMYKColor(this));
        addOperator(new SetNonStrokingDeviceGrayColor(this));
        addOperator(new SetNonStrokingDeviceRGBColor(this));
    }

    /**
     * Stops a page that asks for more work than the budget allows, keeping the
     * text read up to that point. Once time has run out, remaining pages are not
     * started at all.
     */
    @Override
    public void processPage(PDPage page) throws IOException {
        if (budget.isOutOfTime()) {
            incompletePages++;
            return;
        }
        budget.startPage();
        try {
            super.processPage(page);
        } catch (OperatorBudget.Exceeded e) {
            log.warn("Page {} exceeded the content stream budget; its text is only partly extracted.",
                    getCurrentPageNo());
            incompletePages++;
            // The parent writes the page out after processing it, which the
            // exception skipped.
            writePage();
            endPage(page);
        }
    }

    @Override
    protected void processOperator(Operator operator, List<COSBase> operands) throws IOException {
        budget.charge();
        super.processOperator(operator, operands);
    }

    /**
     * Where each page's text starts in the output of getText, by 1-based page
     * number, so a match in the text can be traced back to its page.
     */
    Map<Integer, Integer> getPageStarts() {
        return pageStarts;
    }

    /** Pages whose text was not extracted in full because the budget ran out. */
    int getIncompletePages() {
        return incompletePages;
    }

    @Override
    protected void startPage(PDPage page) throws IOException {
        super.startPage(page);
        currentPageIndex = getCurrentPageNo() - 1;
        if (output instanceof StringWriter written) {
            pageStarts.put(getCurrentPageNo(), written.getBuffer().length());
        }
        // Per-glyph state is only consulted within the page being written, so
        // clearing here keeps these from growing across the whole document.
        pageText.setLength(0);
        pageGlyphs.clear();
        characterColors.clear();
        invisibleModeGlyphs.clear();
        transparentGlyphs.clear();
        trackedGlyphs = 0;
        glyphCapReported = false;
    }

    @Override
    protected void processTextPosition(TextPosition text) {
        // The ceiling is applied BEFORE delegating, because the parent accumulates
        // glyphs for the page in its own list: PDFTextStripper alone, with none of
        // this class involved, dies on a 510 KB page of distinct-position glyphs at
        // a 1 GB heap. Dropping the glyph here is the only way to keep it out of
        // that list. Extraction for the rest of the page is given up deliberately --
        // a partial scan beats an OutOfMemoryError, which is an Error and so unwinds
        // past every catch in the request path.
        if (trackedGlyphs >= MAX_TRACKED_GLYPHS_PER_PAGE) {
            reportGlyphCap();
            return;
        }
        trackedGlyphs++;

        super.processTextPosition(text);

        org.apache.pdfbox.pdmodel.graphics.color.PDColor color = getGraphicsState().getNonStrokingColor();
        if (color != null && color.getColorSpace() != null) {
            try {
                float[] rgb = color.getColorSpace().toRGB(color.getComponents());
                characterColors.put(text, rgb);
            } catch (Exception e) {
                // ignore
            }
        }

        // Text rendering mode 3 (and 7) paint no glyph at all. This is the standard
        // way to attach an invisible OCR layer, and equally the simplest way to hide
        // an injection: unreadable to a human, fully extractable by an LLM.
        try {
            RenderingMode mode = getGraphicsState().getTextState().getRenderingMode();
            if (mode != null && !mode.isFill() && !mode.isStroke()) {
                invisibleModeGlyphs.add(text);
            }
        } catch (Exception e) {
            // ignore - absence of a text state just means we can't judge this glyph
        }

        // Fully transparent fill hides the glyph just as effectively as white-on-white
        try {
            if (getGraphicsState().getNonStrokeAlphaConstant() <= TRANSPARENT_ALPHA) {
                transparentGlyphs.add(text);
            }
        } catch (Exception e) {
            // ignore
        }
    }

    @Override
    protected void writeString(String text, List<TextPosition> textPositions) throws IOException {
        super.writeString(text, textPositions);
        
        // Each mechanism is judged two ways. A line that is mostly hidden is
        // reported whole, however short (the original rule). A line that is
        // mostly visible is still reported when it contains an unbroken hidden
        // stretch long enough to carry an instruction: otherwise appending a
        // white or transparent payload to a long ordinary line kept the hidden
        // share under the threshold and the payload went unreported.
        Predicate<TextPosition> invisible = invisibleModeGlyphs::contains;
        Predicate<TextPosition> transparent = transparentGlyphs::contains;
        Predicate<TextPosition> white = this::isWhite;
        Predicate<TextPosition> tiny = HighlightingTextStripper::isTiny;

        List<String> reasons = new ArrayList<>();
        // Glyphs to quote and highlight, unless the whole line is hidden
        Set<TextPosition> hiddenGlyphs = Collections.newSetFromMap(new IdentityHashMap<>());
        boolean wholeLine = false;

        // Each mechanism is reported by name so the user learns how it was hidden
        List<Mechanism> mechanisms = List.of(
                new Mechanism("invisible text rendering mode (Tr 3)", invisible),
                new Mechanism("fully transparent fill", transparent),
                new Mechanism("white/near-white text", white));
        for (Mechanism mechanism : mechanisms) {
            if (majorityOf(textPositions, mechanism.hidden())) {
                reasons.add(mechanism.name());
                wholeLine = true;
                continue;
            }
            List<List<TextPosition>> runs = hiddenRuns(textPositions, mechanism.hidden());
            if (!runs.isEmpty()) {
                reasons.add(mechanism.name());
                runs.forEach(hiddenGlyphs::addAll);
            }
        }

        // Tiny text has no whole-line rule: a line of footnote-sized text is
        // usually a footnote, and only a stretch long enough to say something
        // is worth reporting.
        List<List<TextPosition>> tinyRuns = hiddenRuns(textPositions, tiny);
        if (!tinyRuns.isEmpty()) {
            float minSizeFound = Float.MAX_VALUE;
            for (List<TextPosition> run : tinyRuns) {
                for (TextPosition tp : run) {
                    minSizeFound = Math.min(minSizeFound, renderedSize(tp));
                }
                hiddenGlyphs.addAll(run);
            }
            reasons.add(String.format("tiny text (size %.1fpt)", minSizeFound));
        }

        if (!reasons.isEmpty()) {
            // Quote and highlight only the hidden part when the rest of the line
            // is readable, rather than presenting the visible words as hidden.
            List<List<TextPosition>> hiddenParts = wholeLine
                    ? List.of(textPositions)
                    : hiddenRuns(textPositions, hiddenGlyphs::contains, 1);
            String trimmedText = wholeLine ? text.trim() : textOf(hiddenParts);
            // Both lists are serialised into the scan response, so a document made of
            // hidden runs would otherwise amplify a small upload into a multi-megabyte
            // body -- expensive to build, and enough to hang the browser rendering it.
            if (!trimmedText.isEmpty() && visualObfuscationFindings.size() < MAX_VISUAL_FINDINGS) {
                visualObfuscationFindings.add(Finding.quoting(
                        "Hidden text via " + String.join(" + ", reasons),
                        "Page " + getCurrentPageNo(),
                        truncate(trimmedText)));

                addHighlight(computeBoundingBox(hiddenParts.stream().flatMap(List::stream).toList()));
                hiddenParts.stream().flatMap(List::stream)
                        .filter(invisible.or(transparent).or(white))
                        .forEach(this::reveal);
            }
        }

        collect(textPositions);
    }

    @Override
    protected void writeWordSeparator() throws IOException {
        super.writeWordSeparator();
        append(" ", null);
    }

    @Override
    protected void writeLineSeparator() throws IOException {
        super.writeLineSeparator();
        append("\n", null);
    }

    @Override
    protected void endPage(PDPage page) throws IOException {
        highlightRuleMatches();
        super.endPage(page);
    }

    /** Adds the glyphs to the page text the rules are matched against, remembering where each came from. */
    private void collect(List<TextPosition> textPositions) {
        TextPosition previous = null;
        for (TextPosition tp : textPositions) {
            if (previous != null && tp.getXDirAdj() - (previous.getXDirAdj() + previous.getWidthDirAdj())
                    > previous.getWidthOfSpace() * 0.5f) {
                append(" ", null);
            }
            // Folded one glyph at a time, so a disguised spelling still matches
            // while every character keeps its position.
            append(TextNormalizer.normalize(tp.getUnicode()), tp);
            previous = tp;
        }
    }

    private void append(String value, TextPosition source) {
        if (highlightPatterns.isEmpty()) {
            return;
        }
        for (int i = 0; i < value.length(); i++) {
            pageText.append(value.charAt(i));
            pageGlyphs.add(source);
        }
    }

    /**
     * Highlights the glyphs of every whole rule match on the page. Matching single
     * words from the rules instead lit up ordinary prose: "with", "developer", and
     * "modernized" for the "mode" in "developer mode".
     */
    private void highlightRuleMatches() {
        String lines = pageText.toString();
        // A rule may span a wrapped line, but not two sentences.
        char[] joined = lines.toCharArray();
        char lastVisible = 0;
        for (int i = 0; i < joined.length; i++) {
            if (joined[i] == '\n' && ".!?\n".indexOf(lastVisible) < 0) {
                joined[i] = ' ';
            }
            if (lines.charAt(i) != ' ') {
                lastVisible = lines.charAt(i);
            }
        }

        BitSet matched = new BitSet(lines.length());
        for (String candidate : List.of(lines, new String(joined))) {
            for (Pattern pattern : highlightPatterns) {
                Matcher matcher = pattern.matcher(candidate);
                for (int found = 0; found < MAX_HIGHLIGHTS_PER_PAGE && matcher.find(); found++) {
                    matched.set(matcher.start(), matcher.end());
                }
            }
        }

        // One rectangle per matched stretch of a line.
        List<TextPosition> stretch = new ArrayList<>();
        for (int i = 0; i <= lines.length(); i++) {
            boolean inStretch = i < lines.length() && matched.get(i) && lines.charAt(i) != '\n';
            if (inStretch) {
                if (pageGlyphs.get(i) != null) {
                    stretch.add(pageGlyphs.get(i));
                }
            } else if (!stretch.isEmpty()) {
                addHighlight(computeBoundingBox(stretch));
                stretch.clear();
            }
        }
    }

    /**
     * An unseen glyph (white, invisible or transparent) the preview redraws in
     * black, so the reader can see what the highlight is covering. Positions are measured from the top left of the page,
     * like the highlight rectangles.
     */
    record RevealedGlyph(float x, float baseline, float width, float size, String text) {}

    private void reveal(TextPosition tp) {
        List<RevealedGlyph> glyphs = revealedPerPage.computeIfAbsent(currentPageIndex, k -> new ArrayList<>());
        if (glyphs.size() < MAX_REVEALED_PER_PAGE) {
            glyphs.add(new RevealedGlyph(tp.getXDirAdj(), tp.getYDirAdj(), tp.getWidthDirAdj(),
                    renderedSize(tp), tp.getUnicode()));
        }
    }

    Map<Integer, List<RevealedGlyph>> getRevealedPerPage() {
        return revealedPerPage;
    }

    /** One way of hiding a glyph, named for the report. */
    private record Mechanism(String name, Predicate<TextPosition> hidden) {}

    private boolean isWhite(TextPosition tp) {
        float[] rgb = characterColors.get(tp);
        return rgb != null && rgb.length >= 3 && contrastAgainstWhite(rgb) < MAX_CONTRAST_AGAINST_WHITE;
    }

    /**
     * WCAG contrast ratio of a colour against white, 1 (identical) to 21 (black).
     * Pure white is only the obvious way to hide text on a white page: #F5F5F5 or
     * a pale yellow is just as unreadable and was missed by a fixed cut-off at 0.97
     * on each channel. Judging by contrast also covers coloured near-whites.
     */
    static float contrastAgainstWhite(float[] rgb) {
        double luminance = 0.2126 * linear(rgb[0]) + 0.7152 * linear(rgb[1]) + 0.0722 * linear(rgb[2]);
        return (float) (1.05 / (luminance + 0.05));
    }

    private static double linear(float channel) {
        double c = Math.max(0, Math.min(1, channel));
        return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    private static boolean isTiny(TextPosition tp) {
        return renderedSize(tp) < TINY_TEXT_PT;
    }

    /**
     * The em height in points as drawn on the page.
     *
     * Not {@code getFontSizeInPt()}: that is rounded down to a whole number, so
     * anything under 1pt came out as 0, and it ignores the page's transformation
     * matrix, so shrinking text with {@code cm} hid its size while ordinary text
     * written as 1pt and scaled up looked tiny.
     */
    private static float renderedSize(TextPosition tp) {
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

    /**
     * Unbroken stretches of hidden glyphs long enough to carry an instruction.
     *
     * A share-of-the-line rule alone misses a hidden payload tacked onto a long
     * visible line, and "any hidden glyph" fires on a footnote marker. Requiring
     * a contiguous run of several characters separates the two. Whitespace
     * glyphs neither count towards a run nor break it, since hidden words are
     * still separated by spaces.
     */
    private static List<List<TextPosition>> hiddenRuns(List<TextPosition> textPositions,
                                                        Predicate<TextPosition> hidden) {
        return hiddenRuns(textPositions, hidden, MIN_HIDDEN_RUN_CHARS);
    }

    private static List<List<TextPosition>> hiddenRuns(List<TextPosition> textPositions,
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
    private static String textOf(List<List<TextPosition>> runs) {
        StringBuilder out = new StringBuilder();
        for (List<TextPosition> run : runs) {
            if (!out.isEmpty()) {
                out.append(" … ");
            }
            TextPosition previous = null;
            for (TextPosition tp : run) {
                // Glyph positions carry no spaces of their own; restore a word
                // break wherever there is a visible gap between glyphs.
                if (previous != null && tp.getXDirAdj() - (previous.getXDirAdj() + previous.getWidthDirAdj())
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
     * Records the glyph ceiling once per page, as a finding rather than only a log
     * line. Giving up extraction silently would hand an author an evasion route --
     * pad a page past the ceiling, then hide the payload behind it -- so the
     * truncation is reported to the reader. A page carrying this many glyphs is
     * itself abnormal: a densely typeset one runs to a few thousand.
     */
    private void reportGlyphCap() {
        if (glyphCapReported) {
            return;
        }
        glyphCapReported = true;
        log.warn("Page {} exceeded {} glyphs; text extraction and visual-obfuscation "
                        + "analysis are truncated for the remainder of the page.",
                getCurrentPageNo(), MAX_TRACKED_GLYPHS_PER_PAGE);
        if (visualObfuscationFindings.size() < MAX_VISUAL_FINDINGS) {
            visualObfuscationFindings.add(Finding.at(String.format(
                    "Abnormal glyph volume — over %,d text-drawing operations on a single page. "
                            + "Analysis of this page was truncated, and content beyond that point "
                            + "was not examined.",
                    MAX_TRACKED_GLYPHS_PER_PAGE),
                    "Page " + getCurrentPageNo()));
        }
    }

    /** Bounds the rectangles held per page, and with them the overlay drawn onto it. */
    private void addHighlight(PDRectangle rect) {
        List<PDRectangle> rects = highlightsPerPage.computeIfAbsent(currentPageIndex, k -> new ArrayList<>());
        if (rects.size() < MAX_HIGHLIGHTS_PER_PAGE) {
            rects.add(rect);
        }
    }

    private static String truncate(String value) {
        return value.length() <= MAX_FINDING_TEXT_CHARS
                ? value
                : value.substring(0, MAX_FINDING_TEXT_CHARS) + "…";
    }

    /**
     * True when enough glyphs in the run carry a property that a stray character
     * or two shouldn't trigger the finding on its own.
     */
    private boolean majorityOf(List<TextPosition> textPositions, Predicate<TextPosition> hidden) {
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

    private PDRectangle computeBoundingBox(List<TextPosition> textPositions) {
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

    public List<Finding> getVisualObfuscationFindings() {
        return visualObfuscationFindings;
    }

    public Map<Integer, List<PDRectangle>> getHighlightsPerPage() {
        return highlightsPerPage;
    }
}
