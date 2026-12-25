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
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingColorN;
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
    private final Map<Integer, List<Highlight>> highlightsPerPage = new HashMap<>();
    private final Map<TextPosition, float[]> characterColors = new java.util.IdentityHashMap<>();
    /** Glyphs painted with a rendering mode that draws nothing (Tr 3 / Tr 7). */
    private final Set<TextPosition> invisibleModeGlyphs =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** Glyphs on the page but wholly outside a clip the content set, so none of them is painted. */
    private final Set<TextPosition> clippedGlyphs =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** Glyphs cut away by the bounding box of the figure (form XObject) drawing them. */
    private final Set<TextPosition> croppedGlyphs =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** Glyphs drawn on a layer (optional content group) that is switched off. */
    private final Set<TextPosition> hiddenLayerGlyphs =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** One entry per open marked-content sequence: true where it puts its content on a layer that is off. */
    private final java.util.ArrayDeque<Boolean> markedContent = new java.util.ArrayDeque<>();
    /** How many layers that are off enclose the content being drawn. */
    private int hiddenLayersOpen;
    /** The bounding box, on the page, of each form XObject being drawn, innermost last. */
    private final java.util.ArrayDeque<java.awt.geom.Rectangle2D> formBoxes = new java.util.ArrayDeque<>();
    /** Glyphs painted with an effectively transparent fill alpha. */
    private final Set<TextPosition> transparentGlyphs =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    /** Colour of the filled shape behind each glyph, when one was drawn before it. */
    private final Map<TextPosition, float[]> characterBackgrounds = new java.util.IdentityHashMap<>();
    /** Filled rectangles painted so far on this page, in drawing order. */
    private final List<Fill> fills = new ArrayList<>();
    /** How many fills had been painted when each glyph was drawn: those after it may cover it. */
    private final Map<TextPosition, Integer> fillsBeforeGlyph = new java.util.IdentityHashMap<>();
    /** Glyph-against-later-fill tests made on this page, against {@link #MAX_COVER_WORK_PER_PAGE}. */
    private long coverWork = 0;
    private boolean coverWorkExceeded = false;
    private int pagesNotCheckedForCover = 0;
    /**
     * Tests allowed per page. A page of text followed by thousands of shapes
     * could otherwise make this quadratic; past it, the page is reported as not
     * fully checked rather than passed as clean.
     */
    private static final long MAX_COVER_WORK_PER_PAGE = 20_000_000L;
    /** Rectangles added to the current path, waiting for a paint operator. */
    private final List<Shape> pendingRectangles = new ArrayList<>();
    /** Corners of the subpath being drawn with m/l, to see whether it is a rectangle. */
    private final List<float[]> subpath = new ArrayList<>();
    private boolean subpathIsRectangle = false;
    /** The subpath has curves (a rounded corner, a circle): a rectangle only if it nearly fills its box. */
    private boolean subpathHasCurve = false;
    /** The box around the points past {@link #MAX_SUBPATH_POINTS}, or null when there are none. */
    private float[] subpathExcess = null;
    /** Stands for a fill whose colour cannot be worked out: a gradient, pattern or image. */
    private static final float[] UNKNOWN_BACKGROUND = new float[0];
    /** Smallest share of its bounding box a curved shape must fill to count as a rounded rectangle. */
    private static final double MIN_ROUNDED_FILL_RATIO = 0.9;
    private static final int MAX_SUBPATH_POINTS = 512;
    private boolean lightTextOnUnknownBackground = false;
    /** The clip set by the last "W n" (minX, minY, maxX, maxY), or null when none. A shading fills it. */
    private float[] clip = null;
    private boolean clipRequested = false;
    private final java.util.ArrayDeque<float[]> clipStack = new java.util.ArrayDeque<>();
    private static final float[] NO_CLIP = new float[0];
    private int currentPageIndex = 0;

    /**
     * Shapes remembered one by one per page. Past it the oldest are merged into
     * a box rather than new ones forgotten: 2,000 specks drawn first would
     * otherwise let a white box over text go unnoticed.
     */
    private static final int MAX_FILLS_PER_PAGE = 2_000;
    /** How many of this page's shapes have been merged; the ones in {@link #fills} came after them. */
    private int mergedFills = 0;
    /** The box around every merged shape, any of which may have been drawn over text. */
    private float[] mergedCover = null;
    /** The box around the merged shapes that can be a background, whose colours are no longer known. */
    private float[] mergedBackground = null;
    private static final int MAX_PENDING_RECTANGLES = 1_000;
    /** A shape this opaque hides what is behind it and sets the text's background. */
    private static final float OPAQUE_ALPHA = 0.5f;

    /**
     * A filled shape in page coordinates and its colour. {@code polygon} is null for a
     * rectangle; otherwise the outline as x,y pairs (curve control points included),
     * so text beside a circle's box is not taken to be on the circle.
     */
    private record Fill(float minX, float minY, float maxX, float maxY, float[] rgb, float[] polygon,
                        float[][] parts, boolean evenOdd, boolean coverOnly) {
        Fill(float minX, float minY, float maxX, float maxY, float[] rgb, float[] polygon) {
            this(minX, minY, maxX, maxY, rgb, polygon, null, false, false);
        }

        Fill(float minX, float minY, float maxX, float maxY, float[] rgb, float[] polygon,
             float[][] parts, boolean evenOdd) {
            this(minX, minY, maxX, maxY, rgb, polygon, parts, evenOdd, false);
        }

        float[] box() {
            return new float[] {minX, minY, maxX, maxY};
        }

        int outlinePoints() {
            int points = polygon != null ? polygon.length / 2 : 0;
            if (parts != null) {
                for (float[] part : parts) {
                    points += part.length / 2;
                }
            }
            return points;
        }
    }

    /**
     * The path being built, in the PDF's own coordinates, for when it is
     * stroked: a line thick enough is painted over whatever lies beneath it,
     * just as a filled box is.
     */
    private final java.awt.geom.Path2D.Float strokePath = new java.awt.geom.Path2D.Float();
    private int strokePathPoints = 0;
    private boolean strokePathTooLong = false;
    private static final int MAX_STROKE_PATH_POINTS = 4_096;
    /** A stroke thinner than this on the page is a rule, an underline or a strikethrough. */
    private static final float MIN_COVER_STROKE_PT = 2f;

    /**
     * A shape added to the current path: its box, its outline unless it is a
     * rectangle, and its corners in the order drawn (which way round it goes
     * decides, under the nonzero rule, whether it is a hole). {@code approximate}
     * when only the box is known, because the outline was past a limit: what is
     * painted lies somewhere inside it.
     */
    private record Shape(float[] box, float[] polygon, float[] corners, boolean approximate) {
        static Shape within(float[] b) {
            return new Shape(b, null, new float[] {b[0], b[1], b[2], b[1], b[2], b[3], b[0], b[3]}, true);
        }
    }

    /** Subpaths of one fill checked against each other for holes; more are taken as separate shapes. */
    private static final int MAX_COMPOUND_PARTS = 64;

    /** Outline points kept per page, and vertex tests allowed per page, so shapes stay bounded. */
    private static final int MAX_POLYGON_POINTS_PER_PAGE = 20_000;
    private static final int MAX_POLYGON_POINTS_PER_SHAPE = 128;
    private static final long MAX_POLYGON_WORK_PER_PAGE = 20_000_000L;
    private int polygonPointsStored = 0;
    private long polygonWork = 0;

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
    /**
     * Letters or digits a wholly hidden line needs to be reported. One character
     * says nothing: it was the "!" of a warning icon or the number on a badge,
     * drawn over a shape this scan cannot see (a glyph from a symbol font).
     */
    private static final int MIN_HIDDEN_LINE_ALNUM = 2;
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
    static final Duration TIME_LIMIT = Duration.ofSeconds(15);

    private final OperatorBudget budget;
    private int incompletePages = 0;
    private final Map<Integer, Integer> pageStarts = new LinkedHashMap<>();

    HighlightingTextStripper(List<Pattern> highlightPatterns, OperatorBudget budget) throws IOException {
        this.highlightPatterns = highlightPatterns;
        this.budget = budget;
        addOperator(new SetNonStrokingColor(this));
        // scn sets ICC, spot (Separation) and pattern colours. Without it, a colour
        // space chosen with cs stayed at its initial colour, which for CMYK is
        // white: every line of an InDesign or Illustrator export read as hidden.
        addOperator(new SetNonStrokingColorN(this));
        addOperator(new SetNonStrokingColorSpace(this));
        addOperator(new SetNonStrokingDeviceCMYKColor(this));
        addOperator(new SetNonStrokingDeviceGrayColor(this));
        addOperator(new SetNonStrokingDeviceRGBColor(this));
        // How thick a stroked line is, so one drawn over text counts as covering it
        addOperator(new org.apache.pdfbox.contentstream.operator.state.SetLineWidth(this));
        addOperator(new org.apache.pdfbox.contentstream.operator.state.SetLineCapStyle(this));
        addOperator(new org.apache.pdfbox.contentstream.operator.state.SetLineJoinStyle(this));
        addOperator(new org.apache.pdfbox.contentstream.operator.state.SetLineMiterLimit(this));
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
        trackFilledRectangles(operator.getName(), operands);
        trackStrokes(operator.getName(), operands);
        trackLayers(operator.getName(), operands);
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
        characterBackgrounds.clear();
        fills.clear();
        mergedFills = 0;
        mergedCover = null;
        mergedBackground = null;
        fillsBeforeGlyph.clear();
        coverWork = 0;
        coverWorkExceeded = false;
        pendingRectangles.clear();
        resetSubpath();
        resetStrokePath();
        clip = null;
        clipRequested = false;
        clipStack.clear();
        polygonPointsStored = 0;
        polygonWork = 0;
        invisibleModeGlyphs.clear();
        transparentGlyphs.clear();
        clippedGlyphs.clear();
        croppedGlyphs.clear();
        formBoxes.clear();
        hiddenLayerGlyphs.clear();
        markedContent.clear();
        hiddenLayersOpen = 0;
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

        setSuppressDuplicateOverlappingText(SlantedText.leavesDuplicatesTo(text));
        super.processTextPosition(text);

        float[] rgb = nonStrokingRgb();
        if (rgb != null) {
            characterColors.put(text, rgb);
        }
        fillsBeforeGlyph.put(text, mergedFills + fills.size());
        float[] background = backgroundBehind(text);
        if (background != null) {
            characterBackgrounds.put(text, background);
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

        if (hiddenLayersOpen > 0) {
            hiddenLayerGlyphs.add(text);
        }

        if (isClippedAway(text)) {
            (outsideAFormBox(text) ? croppedGlyphs : clippedGlyphs).add(text);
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
    protected void writeString(String text, List<TextPosition> written) throws IOException {
        super.writeString(text, written);
        List<TextPosition> textPositions = slantedOriginals.isEmpty() ? written
                : written.stream().map(tp -> slantedOriginals.getOrDefault(tp, tp)).toList();
        
        // Each mechanism is judged two ways. A line that is mostly hidden is
        // reported whole, however short (the original rule). A line that is
        // mostly visible is still reported when it contains an unbroken hidden
        // stretch long enough to carry an instruction: otherwise appending a
        // white or transparent payload to a long ordinary line kept the hidden
        // share under the threshold and the payload went unreported.
        Predicate<TextPosition> invisible = invisibleModeGlyphs::contains;
        // A glyph that is not painted has no colour to judge: its fill is
        // irrelevant, and judging it made a figure's invisible labels read as
        // "the same colour as the background" too.
        Predicate<TextPosition> painted = invisible.negate();
        Predicate<TextPosition> transparent = painted.and(transparentGlyphs::contains);
        Predicate<TextPosition> white = painted.and(this::isWhite);
        Predicate<TextPosition> sameAsBackground = painted.and(this::matchesColouredBackground);
        Predicate<TextPosition> tiny = HighlightingTextStripper::isTiny;
        // An OCR layer is fitted to its words however narrow; it is judged against OCR instead
        Predicate<TextPosition> squashed = painted.and(HighlightingTextStripper::isSquashed);
        Predicate<TextPosition> offPage = outsideVisiblePage(textPositions)::contains;
        Set<TextPosition> clippedHere = notRunningOn(textPositions, clippedGlyphs);
        // Cut away by a figure's crop: counted only when it reads as an instruction
        List<TextPosition> cropped = textPositions.stream().filter(croppedGlyphs::contains).toList();
        if (!cropped.isEmpty() && PdfStructureScanner.looksInstructional(textOf(List.of(cropped)))) {
            clippedHere.addAll(cropped);
        }
        Predicate<TextPosition> clipped = clippedHere::contains;
        // On a layer that is off: counted only when it reads as an instruction,
        // as watermarks and alternative languages are kept on such layers
        List<TextPosition> layered = textPositions.stream().filter(hiddenLayerGlyphs::contains).toList();
        boolean layerInstructs = !layered.isEmpty()
                && PdfStructureScanner.looksInstructional(textOf(List.of(layered)));
        Predicate<TextPosition> onHiddenLayer = tp -> layerInstructs && hiddenLayerGlyphs.contains(tp);

        List<String> reasons = new ArrayList<>();
        // Glyphs to quote and highlight, unless the whole line is hidden
        Set<TextPosition> hiddenGlyphs = Collections.newSetFromMap(new IdentityHashMap<>());
        boolean wholeLine = false;

        // Each mechanism is reported by name so the user learns how it was hidden
        List<Mechanism> mechanisms = List.of(
                new Mechanism(INVISIBLE_MODE, invisible),
                new Mechanism("fully transparent fill", transparent),
                new Mechanism("white/near-white text", white),
                new Mechanism("text the same colour as its background", sameAsBackground),
                new Mechanism(OUTSIDE_PAGE, offPage),
                new Mechanism(CLIPPED_AWAY, clipped),
                new Mechanism(HIDDEN_LAYER, onHiddenLayer),
                new Mechanism(SQUASHED, squashed));
        boolean saysSomething = text.codePoints().filter(Character::isLetterOrDigit).count()
                >= MIN_HIDDEN_LINE_ALNUM;
        for (Mechanism mechanism : mechanisms) {
            if (saysSomething && majorityOf(textPositions, mechanism.hidden())) {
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

        // Covered by something drawn later: held back until a drawing of the
        // page shows whether the cover really hides it (see CoveredTextCheck)
        if (reasons.isEmpty() && saysSomething) {
            holdCoveredText(text, textPositions, painted.and(this::isCoveredLater));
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
            boolean onlyInvisible = reasons.size() == 1 && reasons.get(0).equals(INVISIBLE_MODE);
            if (!trimmedText.isEmpty() && onlyInvisible && !invisibleLinesReported
                    && invisibleLines.size() < MAX_INVISIBLE_LINES) {
                List<TextPosition> glyphs = hiddenParts.stream().flatMap(List::stream).toList();
                invisibleLines.add(new InvisibleLine(currentPageIndex, highlightOf(glyphs), trimmedText,
                        "Hidden text via " + INVISIBLE_MODE,
                        glyphs.stream().filter(invisible).map(this::revealedGlyph).toList(),
                        overlaps(glyphs), drawnOf(glyphs)));
            } else if (!trimmedText.isEmpty() && visualObfuscationFindings.size() < MAX_VISUAL_FINDINGS) {
                visualObfuscationFindings.add(Finding.quoting(
                        "Hidden text via " + String.join(" + ", reasons),
                        "Page " + getCurrentPageNo(),
                        truncate(trimmedText)));

                addHighlight(highlightOf(hiddenParts.stream().flatMap(List::stream).toList()));
                hiddenParts.stream().flatMap(List::stream)
                        .filter(invisible.or(transparent).or(white))
                        .forEach(this::reveal);
            }
        }

        collect(textPositions);
    }

    /** While a slanted line is written: the glyph on the page behind each levelled one. */
    private final Map<TextPosition, TextPosition> slantedOriginals = new IdentityHashMap<>();

    @Override
    protected void writePage() throws IOException {
        SlantedText.writePage(charactersByArticle, slantedOriginals, super::writePage);
    }

    @Override
    protected void writePageEnd() throws IOException {
        super.writePageEnd();
        append("\n", null);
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
            if (previous != null && SlantedText.gapBetween(previous, tp)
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
                addHighlight(highlightOf(stretch));
                stretch.clear();
            }
        }
    }

    /**
     * An unseen glyph (white, invisible or transparent) the preview redraws in
     * black, so the reader can see what the highlight is covering. In the page's
     * own coordinates, like {@link Highlight}.
     *
     * @param along the direction the text runs in
     * @param up    the direction its letters stand in
     */
    record RevealedGlyph(float x, float y, float[] along, float[] up, float width, float size, String text) {}

    private void reveal(TextPosition tp) {
        addRevealed(currentPageIndex, revealedGlyph(tp));
    }

    private RevealedGlyph revealedGlyph(TextPosition tp) {
        PDRectangle crop = getCurrentPage().getCropBox();
        org.apache.pdfbox.util.Matrix m = tp.getTextMatrix();
        return new RevealedGlyph(m.getTranslateX() + crop.getLowerLeftX(), m.getTranslateY() + crop.getLowerLeftY(),
                alongOf(m), upOf(m), SlantedText.widthOf(tp), renderedSize(tp), tp.getUnicode());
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
    private Highlight highlightOf(List<TextPosition> glyphs) {
        TextPosition first = glyphs.stream()
                .filter(tp -> tp.getUnicode() != null && !tp.getUnicode().isBlank())
                .findFirst().orElse(glyphs.isEmpty() ? null : glyphs.get(0));
        if (first == null) {
            return new Highlight(new float[8]);
        }
        float[] along = alongOf(first.getTextMatrix());
        float[] across = {-along[1], along[0]};
        float from = Float.MAX_VALUE, to = -Float.MAX_VALUE, bottom = Float.MAX_VALUE, top = -Float.MAX_VALUE;
        for (TextPosition tp : glyphs) {
            float[] quad = glyphQuad(tp);
            for (int i = 0; i < quad.length; i += 2) {
                float a = quad[i] * along[0] + quad[i + 1] * along[1];
                float b = quad[i] * across[0] + quad[i + 1] * across[1];
                from = Math.min(from, a);
                to = Math.max(to, a);
                bottom = Math.min(bottom, b);
                top = Math.max(top, b);
            }
        }
        PDRectangle crop = getCurrentPage().getCropBox();
        float[] corners = new float[8];
        float[][] ends = {{from, bottom}, {to, bottom}, {to, top}, {from, top}};
        for (int i = 0; i < 4; i++) {
            corners[2 * i] = ends[i][0] * along[0] + ends[i][1] * across[0] + crop.getLowerLeftX();
            corners[2 * i + 1] = ends[i][0] * along[1] + ends[i][1] * across[1] + crop.getLowerLeftY();
        }
        return new Highlight(corners);
    }

    private void addRevealed(int pageIndex, RevealedGlyph glyph) {
        List<RevealedGlyph> glyphs = revealedPerPage.computeIfAbsent(pageIndex, k -> new ArrayList<>());
        if (glyphs.size() < MAX_REVEALED_PER_PAGE && Float.isFinite(glyph.x()) && Float.isFinite(glyph.y())) {
            glyphs.add(glyph);
        }
    }

    Map<Integer, List<RevealedGlyph>> getRevealedPerPage() {
        reportInvisibleLines(line -> false);
        return revealedPerPage;
    }

    /**
     * A line hidden only by rendering mode 3, held back from the report. Such
     * text is also how a searchable copy is laid over what the page draws: the
     * OCR layer of a scan, or figure labels turned into outlines. The caller
     * can compare it with the page as drawn before it is reported.
     *
     * @param box         where it sits, from the top left of the page, in points
     * @param text        what it says
     * @param overlapping whether two invisible texts were drawn over each other
     *                    there, which no OCR layer does: sorted by position their
     *                    letters interleave, and a tool reading in drawing order
     *                    sees each one whole
     */
    record InvisibleLine(int pageIndex, Highlight highlight, String text, String description,
                         List<RevealedGlyph> glyphs, boolean overlapping, Drawn drawn) {}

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

    private Drawn drawnOf(List<TextPosition> textPositions) {
        PDRectangle crop = getCurrentPage().getCropBox();
        int rotation = ((getCurrentPage().getRotation() % 360) + 360) % 360;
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
    private static float[] glyphQuad(TextPosition tp) {
        org.apache.pdfbox.util.Matrix m = tp.getTextMatrix();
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
    private static float[] alongOf(org.apache.pdfbox.util.Matrix m) {
        return unit(m.getScaleX(), m.getShearY(), 1, 0);
    }

    /** The direction its letters stand in, of length 1. */
    private static float[] upOf(org.apache.pdfbox.util.Matrix m) {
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

    /** Lines held back for comparison; past this, they are reported straight away. */
    private static final int MAX_INVISIBLE_LINES = 2_000;
    private final List<InvisibleLine> invisibleLines = new ArrayList<>();
    private boolean invisibleLinesReported = false;

    /** The lines hidden only by rendering mode 3, not yet reported. */
    List<InvisibleLine> getInvisibleLines() {
        return invisibleLinesReported ? List.of() : invisibleLines;
    }

    /**
     * Reports the held-back lines, except those the caller found to be a copy of
     * what the page shows. Once only: later calls do nothing. Reading the
     * findings, highlights or revealed glyphs reports any still held back.
     */
    void reportInvisibleLines(Predicate<InvisibleLine> isVisibleCopy) {
        if (invisibleLinesReported) {
            return;
        }
        invisibleLinesReported = true;
        for (InvisibleLine line : invisibleLines) {
            if (isVisibleCopy.test(line) || visualObfuscationFindings.size() >= MAX_VISUAL_FINDINGS) {
                continue;
            }
            visualObfuscationFindings.add(Finding.quoting(line.description(),
                    "Page " + (line.pageIndex() + 1), truncate(line.text())));
            addHighlight(line.pageIndex(), line.highlight());
            line.glyphs().forEach(glyph -> addRevealed(line.pageIndex(), glyph));
        }
        invisibleLines.clear();
    }

    private static final String INVISIBLE_MODE = "invisible text rendering mode (Tr 3)";

    static final String COVERED = "Hidden text via text covered by a shape or image drawn over it";

    /** Lines held back for a drawing of the page; past this, the rest are reported as not checked. */
    private static final int MAX_COVERED_LINES = 500;
    private final List<InvisibleLine> coveredLines = new ArrayList<>();
    private int coveredLinesDropped = 0;

    /**
     * Text with an opaque shape or image painted over it after it was drawn.
     * Not reported yet: the shape may be cut down by a clip, the image may be
     * transparent there, or it may blend rather than cover. The caller draws
     * the page to see, then hands the lines that really are hidden to
     * {@link #holdForComparison}.
     */
    List<InvisibleLine> getCoveredLines() {
        return coveredLines;
    }

    /** Lines past the cap on covered lines, which were not checked at all. */
    int getCoveredLinesDropped() {
        return coveredLinesDropped;
    }

    /** Pages where the search for covered text ran out of its work budget. */
    int getPagesNotCheckedForCover() {
        return pagesNotCheckedForCover;
    }

    /**
     * Adds lines to those compared with what the page shows before they are
     * reported, as invisible text is: a scan's text layer with the page image
     * drawn over it is a copy of what the reader sees, not hidden text.
     */
    void holdForComparison(List<InvisibleLine> lines) {
        for (InvisibleLine line : lines) {
            if (invisibleLinesReported || invisibleLines.size() >= MAX_INVISIBLE_LINES) {
                if (visualObfuscationFindings.size() < MAX_VISUAL_FINDINGS) {
                    visualObfuscationFindings.add(Finding.quoting(line.description(),
                            "Page " + (line.pageIndex() + 1), truncate(line.text())));
                    addHighlight(line.pageIndex(), line.highlight());
                }
            } else {
                invisibleLines.add(line);
            }
        }
    }

    private void holdCoveredText(String text, List<TextPosition> textPositions, Predicate<TextPosition> covered) {
        List<List<TextPosition>> parts = majorityOf(textPositions, covered)
                ? List.of(textPositions)
                : hiddenRuns(textPositions, covered);
        for (List<TextPosition> part : parts) {
            if (coveredLines.size() >= MAX_COVERED_LINES) {
                coveredLinesDropped++;
                continue;
            }
            String quoted = part == textPositions ? text.trim() : textOf(List.of(part));
            // Figures leave labels under what is drawn over them: the tick
            // numbers of a plot panel stacked beneath the next, a stray copy
            // of a box's title. An instruction needs a sentence.
            if (wordsIn(quoted) < MIN_COVERED_WORDS) {
                continue;
            }
            coveredLines.add(new InvisibleLine(currentPageIndex, highlightOf(part), quoted, COVERED,
                    part.stream().map(this::revealedGlyph).toList(), false, drawnOf(part)));
        }
    }

    /** Words with a letter in them that covered text needs to be reported. */
    private static final int MIN_COVERED_WORDS = 3;

    private static int wordsIn(String text) {
        int words = 0;
        for (String token : text.split("[\\s\\u00a0]+")) {
            if (token.codePoints().anyMatch(Character::isLetter)) {
                words++;
            }
        }
        return words;
    }

    /** Whether an opaque fill or image painted after the glyph reaches its middle. */
    private boolean isCoveredLater(TextPosition tp) {
        Integer before = fillsBeforeGlyph.get(tp);
        if (before == null || before >= mergedFills + fills.size() || coverWorkExceeded) {
            return false;
        }
        try {
            // The middle of the glyph, whichever way it runs
            float[] quad = glyphQuad(tp);
            PDRectangle crop = getCurrentPage().getCropBox();
            float x = (quad[0] + quad[6]) / 2 + crop.getLowerLeftX();
            float y = (quad[1] + quad[7]) / 2 + crop.getLowerLeftY();
            if (before < mergedFills && contains(mergedCover, x, y)) {
                return true;
            }
            for (int i = Math.max(0, before - mergedFills); i < fills.size(); i++) {
                if (++coverWork > MAX_COVER_WORK_PER_PAGE) {
                    coverWorkExceeded = true;
                    pagesNotCheckedForCover++;
                    return false;
                }
                if (paints(fills.get(i), x, y)) {
                    return true;
                }
            }
        } catch (Exception e) {
            // not known to be covered
        }
        return false;
    }

    /**
     * Whether the fill paints the point. Past the page's budget for outline
     * tests, any point in its box counts: that only sends the text on to be
     * checked against a drawing of the page.
     */
    private boolean paints(Fill fill, float x, float y) {
        if (x < fill.minX() || x > fill.maxX() || y < fill.minY() || y > fill.maxY()) {
            return false;
        }
        if (fill.parts() == null && fill.polygon() == null) {
            return true;
        }
        if (polygonWork > MAX_POLYGON_WORK_PER_PAGE) {
            return true;
        }
        if (fill.parts() != null) {
            for (float[] part : fill.parts()) {
                polygonWork += part.length / 2;
            }
            return insideCompound(fill.parts(), fill.evenOdd(), x, y);
        }
        polygonWork += fill.polygon().length / 2;
        return insidePolygon(fill.polygon(), x, y);
    }

    /** True when a glyph starts before the one beside it is half drawn: two texts laid over each other. */
    private static boolean overlaps(List<TextPosition> glyphs) {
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

    /** One way of hiding a glyph, named for the report. */
    private record Mechanism(String name, Predicate<TextPosition> hidden) {}

    /** The current fill colour as RGB, or null when it cannot be worked out (patterns, say). */
    private float[] nonStrokingRgb() {
        org.apache.pdfbox.pdmodel.graphics.color.PDColor color = getGraphicsState().getNonStrokingColor();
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

    /**
     * Remembers the rectangles that are filled, so text drawn over one is judged
     * against that colour and not against an assumed white page. A heading in
     * white on a dark banner is ordinary design; the same colour as its banner
     * is not. Only rectangles are followed: they are what banners, table headers
     * and page backgrounds are made of. They are read however they are drawn: the
     * {@code re} operator, a closed four-corner path ({@code m}/{@code l}, as
     * pdf-lib emits), or a path with rounded corners ({@code c}, as browsers
     * emit for {@code border-radius}) that still fills nearly all of its box.
     * A fill whose colour is a gradient or pattern, and any image drawn beneath
     * text, is remembered as "unknown", so text on it is neither trusted nor
     * reported as hidden.
     */
    private void trackFilledRectangles(String operator, List<COSBase> operands) {
        try {
            switch (operator) {
                case "m" -> {
                    endSubpath();
                    addSubpathPoints(operands, 2, false);
                }
                case "l" -> addSubpathPoints(operands, 2, false);
                case "c" -> addSubpathPoints(operands, 6, true);
                case "v", "y" -> addSubpathPoints(operands, 4, true);
                case "re" -> {
                    if (operands.size() >= 4
                            && operands.stream().allMatch(o -> o instanceof org.apache.pdfbox.cos.COSNumber)) {
                        float x = ((org.apache.pdfbox.cos.COSNumber) operands.get(0)).floatValue();
                        float y = ((org.apache.pdfbox.cos.COSNumber) operands.get(1)).floatValue();
                        float w = ((org.apache.pdfbox.cos.COSNumber) operands.get(2)).floatValue();
                        float h = ((org.apache.pdfbox.cos.COSNumber) operands.get(3)).floatValue();
                        org.apache.pdfbox.util.Matrix ctm = getGraphicsState().getCurrentTransformationMatrix();
                        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
                        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
                        float[] corners = new float[8];
                        int i = 0;
                        // In the order re draws them, so the direction is kept
                        for (float[] corner : new float[][] {{x, y}, {x + w, y}, {x + w, y + h}, {x, y + h}}) {
                            java.awt.geom.Point2D.Float point = ctm.transformPoint(corner[0], corner[1]);
                            corners[i++] = point.x;
                            corners[i++] = point.y;
                            minX = Math.min(minX, point.x);
                            maxX = Math.max(maxX, point.x);
                            minY = Math.min(minY, point.y);
                            maxY = Math.max(maxY, point.y);
                        }
                        addPending(new Shape(new float[] {minX, minY, maxX, maxY}, null, corners, false));
                    }
                }
                case "f", "F", "f*", "B", "B*", "b", "b*" -> {
                    endSubpath();
                    if (!pendingRectangles.isEmpty()
                            && getGraphicsState().getNonStrokeAlphaConstant() >= OPAQUE_ALPHA) {
                        float[] rgb = nonStrokingRgb();
                        if (pendingRectangles.size() > 1 && pendingRectangles.size() <= MAX_COMPOUND_PARTS
                                && anyOverlap(pendingRectangles)) {
                            addCompoundFill(rgb != null ? rgb : UNKNOWN_BACKGROUND, operator.endsWith("*"));
                            pendingRectangles.clear();
                            return;
                        }
                        for (Shape shape : pendingRectangles) {
                            float[] b = shape.box();
                            addFill(new Fill(b[0], b[1], b[2], b[3],
                                    rgb != null && !shape.approximate() ? rgb : UNKNOWN_BACKGROUND,
                                    shape.polygon()));
                        }
                    }
                    pendingRectangles.clear();
                }
                case "q" -> clipStack.push(clip != null ? clip : NO_CLIP);
                case "Q" -> {
                    if (!clipStack.isEmpty()) {
                        float[] saved = clipStack.pop();
                        clip = saved == NO_CLIP ? null : saved;
                    }
                }
                case "W", "W*" -> clipRequested = true;
                // A gradient painted straight into the clip, as WebKit and others do
                case "sh" -> {
                    float[] area = clip;
                    if (area == null) {
                        PDRectangle crop = getCurrentPage().getCropBox();
                        area = new float[] {crop.getLowerLeftX(), crop.getLowerLeftY(),
                                crop.getUpperRightX(), crop.getUpperRightY()};
                    }
                    addFill(new Fill(area[0], area[1], area[2], area[3], UNKNOWN_BACKGROUND, null));
                }
                // An image drawn under text: its colours are not known, whatever it is for
                case "Do" -> {
                    if (operands.size() == 1 && operands.get(0) instanceof org.apache.pdfbox.cos.COSName name
                            && getResources() != null && getResources().isImageXObject(name)) {
                        addImage();
                    }
                }
                // An inline image, written into the content stream itself
                case "BI" -> addImage();
                // Ends a path without painting it (also how a clip is finished)
                case "n" -> {
                    endSubpath();
                    if (clipRequested && !pendingRectangles.isEmpty()) {
                        float[] added = unionOf(pendingRectangles);
                        clip = intersect(clip, added);
                        // Into PDFBox's own state as well, which saves and restores
                        // it with q and Q and around form XObjects, so a clip ends
                        // where the PDF ends it. The rectangles' outer box, so the
                        // area kept is never smaller than what the PDF shows.
                        getGraphicsState().intersectClippingPath(new java.awt.geom.Area(
                                new java.awt.geom.Rectangle2D.Float(added[0], added[1],
                                        Math.max(0, added[2] - added[0]), Math.max(0, added[3] - added[1]))));
                    }
                    clipRequested = false;
                    pendingRectangles.clear();
                    resetSubpath();
                }
                case "S", "s" -> {
                    clipRequested = false;
                    pendingRectangles.clear();
                    resetSubpath();
                }
                default -> { }
            }
        } catch (Exception e) {
            // Background tracking is best-effort: without it text is judged on white.
            pendingRectangles.clear();
            resetSubpath();
        }
    }

    /** Remembers a painted shape, merging the oldest half into one box when there are too many. */
    private void addFill(Fill fill) {
        if (fills.size() >= MAX_FILLS_PER_PAGE) {
            List<Fill> oldest = fills.subList(0, MAX_FILLS_PER_PAGE / 2);
            for (Fill old : oldest) {
                mergedCover = union(mergedCover, old.box());
                if (!old.coverOnly()) {
                    mergedBackground = union(mergedBackground, old.box());
                }
                polygonPointsStored = Math.max(0, polygonPointsStored - old.outlinePoints());
            }
            mergedFills += oldest.size();
            oldest.clear();
        }
        fills.add(fill);
    }

    /** Adds a shape to the current path; past the limit, the last one grows to take in the rest. */
    private void addPending(Shape shape) {
        if (pendingRectangles.size() < MAX_PENDING_RECTANGLES) {
            pendingRectangles.add(shape);
            return;
        }
        int last = pendingRectangles.size() - 1;
        pendingRectangles.set(last, Shape.within(union(pendingRectangles.get(last).box(), shape.box())));
    }

    /** The box around both; {@code box} may be null. */
    private static float[] union(float[] box, float[] added) {
        if (box == null) {
            return added.clone();
        }
        return new float[] {Math.min(box[0], added[0]), Math.min(box[1], added[1]),
                Math.max(box[2], added[2]), Math.max(box[3], added[3])};
    }

    private static boolean contains(float[] box, float x, float y) {
        return box != null && x >= box[0] && x <= box[2] && y >= box[1] && y <= box[3];
    }

    /** Remembers the area an image is drawn into, the unit square under the current transform. */
    private void addImage() {
        org.apache.pdfbox.util.Matrix ctm = getGraphicsState().getCurrentTransformationMatrix();
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (float[] corner : new float[][] {{0, 0}, {1, 0}, {0, 1}, {1, 1}}) {
            java.awt.geom.Point2D.Float point = ctm.transformPoint(corner[0], corner[1]);
            minX = Math.min(minX, point.x);
            maxX = Math.max(maxX, point.x);
            minY = Math.min(minY, point.y);
            maxY = Math.max(maxY, point.y);
        }
        addFill(new Fill(minX, minY, maxX, maxY, UNKNOWN_BACKGROUND, null));
    }

    /**
     * Follows the path for stroking, so a thick line drawn over text counts as
     * covering it. Only the outline the stroke paints counts: a frame drawn
     * around a paragraph covers its edge, not the words inside. Stroked lines
     * only cover; they are not taken as the background of text drawn on them.
     */
    private void trackStrokes(String operator, List<COSBase> operands) {
        try {
            switch (operator) {
                case "m" -> {
                    float[] p = numbers(operands, 2);
                    if (p != null && strokePathHasRoom(1)) {
                        strokePath.moveTo(p[0], p[1]);
                    }
                }
                case "l" -> {
                    float[] p = numbers(operands, 2);
                    if (p != null && strokePathHasRoom(1)) {
                        strokePath.lineTo(p[0], p[1]);
                    }
                }
                case "c" -> {
                    float[] p = numbers(operands, 6);
                    if (p != null && strokePathHasRoom(3)) {
                        strokePath.curveTo(p[0], p[1], p[2], p[3], p[4], p[5]);
                    }
                }
                case "v" -> {
                    float[] p = numbers(operands, 4);
                    java.awt.geom.Point2D current = strokePath.getCurrentPoint();
                    if (p != null && current != null && strokePathHasRoom(3)) {
                        strokePath.curveTo((float) current.getX(), (float) current.getY(), p[0], p[1], p[2], p[3]);
                    }
                }
                case "y" -> {
                    float[] p = numbers(operands, 4);
                    if (p != null && strokePathHasRoom(3)) {
                        strokePath.curveTo(p[0], p[1], p[2], p[3], p[2], p[3]);
                    }
                }
                case "re" -> {
                    float[] p = numbers(operands, 4);
                    if (p != null && strokePathHasRoom(4)) {
                        strokePath.moveTo(p[0], p[1]);
                        strokePath.lineTo(p[0] + p[2], p[1]);
                        strokePath.lineTo(p[0] + p[2], p[1] + p[3]);
                        strokePath.lineTo(p[0], p[1] + p[3]);
                        strokePath.closePath();
                    }
                }
                case "h" -> strokePath.closePath();
                case "s", "b", "b*" -> {
                    strokePath.closePath();
                    addStroke();
                    resetStrokePath();
                }
                case "S", "B", "B*" -> {
                    addStroke();
                    resetStrokePath();
                }
                case "f", "F", "f*", "n" -> resetStrokePath();
                default -> { }
            }
        } catch (Exception e) {
            // A path that cannot be followed (a line with no start) is not a cover
            resetStrokePath();
        }
    }

    private boolean strokePathHasRoom(int points) {
        if (strokePathPoints + points > MAX_STROKE_PATH_POINTS) {
            strokePathTooLong = true;
            return false;
        }
        strokePathPoints += points;
        return true;
    }

    private void resetStrokePath() {
        strokePath.reset();
        strokePathPoints = 0;
        strokePathTooLong = false;
    }

    /** The first {@code count} operands as numbers, or null when they are not all numbers. */
    private static float[] numbers(List<COSBase> operands, int count) {
        if (operands.size() < count) {
            return null;
        }
        float[] values = new float[count];
        for (int i = 0; i < count; i++) {
            if (!(operands.get(i) instanceof org.apache.pdfbox.cos.COSNumber number)) {
                return null;
            }
            values[i] = number.floatValue();
        }
        return values;
    }

    /**
     * Remembers the area an opaque stroke paints, when the line is thick enough
     * to hide text. A path too long to follow, or an outline past the page's
     * budget, is kept as its box: that only sends the text beneath it on to be
     * checked against a drawing of the page.
     */
    private void addStroke() {
        org.apache.pdfbox.pdmodel.graphics.state.PDGraphicsState state = getGraphicsState();
        if (strokePathPoints == 0
                || state.getAlphaConstant() < OPAQUE_ALPHA) {
            return;
        }
        java.awt.geom.AffineTransform toPage = state.getCurrentTransformationMatrix().createAffineTransform();
        float width = state.getLineWidth();
        if (width * Math.sqrt(Math.abs(toPage.getDeterminant())) < MIN_COVER_STROKE_PT) {
            return;
        }
        java.awt.Shape painted;
        if (strokePathTooLong) {
            java.awt.geom.Rectangle2D box = strokePath.getBounds2D();
            painted = new java.awt.geom.Rectangle2D.Double(box.getX() - width / 2, box.getY() - width / 2,
                    box.getWidth() + width, box.getHeight() + width);
        } else {
            int cap = Math.max(0, Math.min(2, state.getLineCap()));
            int join = Math.max(0, Math.min(2, state.getLineJoin()));
            painted = new java.awt.BasicStroke(width, cap, join, Math.max(1f, state.getMiterLimit()))
                    .createStrokedShape(strokePath);
        }
        painted = toPage.createTransformedShape(painted);
        java.awt.geom.Rectangle2D box = painted.getBounds2D();
        float minX = (float) box.getMinX(), minY = (float) box.getMinY();
        float maxX = (float) box.getMaxX(), maxY = (float) box.getMaxY();

        List<float[]> parts = new ArrayList<>();
        List<Float> part = new ArrayList<>();
        int points = 0;
        float[] segment = new float[6];
        for (java.awt.geom.PathIterator it = painted.getPathIterator(null, 0.5); !it.isDone(); it.next()) {
            int type = it.currentSegment(segment);
            if (type == java.awt.geom.PathIterator.SEG_MOVETO && !part.isEmpty()) {
                parts.add(toArray(part));
                part.clear();
            }
            if (type != java.awt.geom.PathIterator.SEG_CLOSE) {
                part.add(segment[0]);
                part.add(segment[1]);
                points++;
            }
            if (polygonPointsStored + points > MAX_POLYGON_POINTS_PER_PAGE) {
                addFill(new Fill(minX, minY, maxX, maxY, UNKNOWN_BACKGROUND, null, null, false, true));
                return;
            }
        }
        if (!part.isEmpty()) {
            parts.add(toArray(part));
        }
        if (parts.isEmpty()) {
            return;
        }
        polygonPointsStored += points;
        // A stroke's outline is filled by the nonzero rule
        addFill(new Fill(minX, minY, maxX, maxY, UNKNOWN_BACKGROUND, null,
                parts.toArray(float[][]::new), false, true));
    }

    private static float[] toArray(List<Float> values) {
        float[] array = new float[values.size()];
        for (int i = 0; i < array.length; i++) {
            array[i] = values.get(i);
        }
        return array;
    }

    /** True when two of the shapes overlap by more than a hairline, so one may cut a hole in another. */
    private static boolean anyOverlap(List<Shape> shapes) {
        for (int i = 0; i < shapes.size(); i++) {
            float[] a = shapes.get(i).box();
            for (int j = i + 1; j < shapes.size(); j++) {
                float[] b = shapes.get(j).box();
                if (Math.min(a[2], b[2]) - Math.max(a[0], b[0]) > 0.5f
                        && Math.min(a[3], b[3]) - Math.max(a[1], b[1]) > 0.5f) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * One fill of several overlapping subpaths, kept whole so that a hole is a
     * hole: the white middle of a ring, or of a warning triangle drawn as an
     * outer and an inner path, is not the ring's colour. Too many points for
     * the page budget, and the area is taken as unknown.
     */
    private void addCompoundFill(float[] rgb, boolean evenOdd) {
        float[] box = unionOf(pendingRectangles);
        int points = pendingRectangles.stream().mapToInt(s -> s.corners().length / 2).sum();
        if (polygonPointsStored + points > MAX_POLYGON_POINTS_PER_PAGE
                || pendingRectangles.stream().anyMatch(Shape::approximate)) {
            addFill(new Fill(box[0], box[1], box[2], box[3], UNKNOWN_BACKGROUND, null));
            return;
        }
        polygonPointsStored += points;
        float[][] parts = pendingRectangles.stream().map(Shape::corners).toArray(float[][]::new);
        addFill(new Fill(box[0], box[1], box[2], box[3], rgb, null, parts, evenOdd));
    }

    /** Whether the point is painted by the subpaths filled together, by the even-odd or nonzero rule. */
    private static boolean insideCompound(float[][] parts, boolean evenOdd, float x, float y) {
        int crossings = 0;
        int winding = 0;
        for (float[] points : parts) {
            int n = points.length / 2;
            for (int i = 0, j = n - 1; i < n; j = i++) {
                float x1 = points[2 * j], y1 = points[2 * j + 1];
                float x2 = points[2 * i], y2 = points[2 * i + 1];
                if ((y1 > y) != (y2 > y) && x < (x2 - x1) * (y - y1) / (y2 - y1) + x1) {
                    crossings++;
                    winding += y2 > y1 ? 1 : -1;
                }
            }
        }
        return evenOdd ? crossings % 2 == 1 : winding != 0;
    }

    private static float[] unionOf(List<Shape> shapes) {
        float[] union = null;
        for (Shape shape : shapes) {
            union = union(union, shape.box());
        }
        return union;
    }

    private static float[] intersect(float[] current, float[] added) {
        if (current == null) {
            return added;
        }
        return new float[] {Math.max(current[0], added[0]), Math.max(current[1], added[1]),
                Math.min(current[2], added[2]), Math.min(current[3], added[3])};
    }

    private void resetSubpath() {
        subpath.clear();
        subpathIsRectangle = false;
        subpathHasCurve = false;
        subpathExcess = null;
    }

    /** Adds the points of an m, l, c, v or y operator, in page coordinates. */
    private void addSubpathPoints(List<COSBase> operands, int numbers, boolean curve) {
        if (operands.size() < numbers
                || !operands.subList(0, numbers).stream().allMatch(o -> o instanceof org.apache.pdfbox.cos.COSNumber)) {
            resetSubpath();
            return;
        }
        if (subpath.isEmpty()) {
            subpathIsRectangle = true;
        }
        boolean tooLong = subpathExcess != null || subpath.size() + numbers / 2 > MAX_SUBPATH_POINTS;
        subpathHasCurve |= curve;
        org.apache.pdfbox.util.Matrix ctm = getGraphicsState().getCurrentTransformationMatrix();
        for (int i = 0; i < numbers; i += 2) {
            java.awt.geom.Point2D.Float point = ctm.transformPoint(
                    ((org.apache.pdfbox.cos.COSNumber) operands.get(i)).floatValue(),
                    ((org.apache.pdfbox.cos.COSNumber) operands.get(i + 1)).floatValue());
            if (tooLong) {
                subpathExcess = union(subpathExcess, new float[] {point.x, point.y, point.x, point.y});
            } else {
                subpath.add(new float[] {point.x, point.y});
            }
        }
    }

    /** Ends the m/l/c subpath, keeping it as a rectangle if it is one, or fills its box almost fully. */
    private void endSubpath() {
        try {
            int count = subpath.size();
            if (!subpathIsRectangle || count < 3) {
                return;
            }
            float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
            float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
            for (float[] p : subpath) {
                minX = Math.min(minX, p[0]);
                maxX = Math.max(maxX, p[0]);
                minY = Math.min(minY, p[1]);
                maxY = Math.max(maxY, p[1]);
            }
            if (subpathExcess != null) {
                addPending(Shape.within(union(subpathExcess, new float[] {minX, minY, maxX, maxY})));
                return;
            }
            if (!(maxX > minX && maxY > minY)) {
                return;
            }
            boolean accepted;
            float[] outline = null;
            if (!subpathHasCurve) {
                // Four corners (and optionally the start again), each on a corner of the box
                boolean corners = count == 4 || (count == 5 && sameCorner(subpath.get(0), subpath.get(4)));
                for (int i = 0; corners && i < 4; i++) {
                    float[] p = subpath.get(i);
                    corners = (near(p[0], minX) || near(p[0], maxX)) && (near(p[1], minY) || near(p[1], maxY));
                }
                accepted = corners;
            } else {
                // A circle, a triangle or a leaf is not a background for the whole box.
                // A rounded rectangle fills nearly all of it, whatever the corner radius.
                accepted = polygonArea(subpath) >= MIN_ROUNDED_FILL_RATIO * (maxX - minX) * (maxY - minY);
            }
            // A finely drawn circle (draw.io emits ~190 points) is thinned to every
            // n-th point rather than dropped: dropped, the badge was forgotten and
            // the white digit on it was judged against the page.
            int stride = (count + MAX_POLYGON_POINTS_PER_SHAPE - 1) / MAX_POLYGON_POINTS_PER_SHAPE;
            int kept = (count + stride - 1) / stride;
            float[] points = new float[kept * 2];
            for (int i = 0; i < kept; i++) {
                points[2 * i] = subpath.get(i * stride)[0];
                points[2 * i + 1] = subpath.get(i * stride)[1];
            }
            if (!accepted && polygonPointsStored + kept > MAX_POLYGON_POINTS_PER_PAGE) {
                addPending(Shape.within(new float[] {minX, minY, maxX, maxY}));
                return;
            }
            if (!accepted) {
                // Not a box: a circle, a triangle, a leaf. Kept by its outline.
                outline = points;
                polygonPointsStored += kept;
            }
            addPending(new Shape(new float[] {minX, minY, maxX, maxY}, outline, points, false));
        } finally {
            resetSubpath();
        }
    }

    /** Shoelace area of the points taken in order, curve control points included. */
    private static double polygonArea(List<float[]> points) {
        double sum = 0;
        for (int i = 0; i < points.size(); i++) {
            float[] a = points.get(i);
            float[] b = points.get((i + 1) % points.size());
            sum += (double) a[0] * b[1] - (double) b[0] * a[1];
        }
        return Math.abs(sum) / 2;
    }

    /** Even-odd ray casting over the outline given as x,y pairs. */
    private static boolean insidePolygon(float[] points, float x, float y) {
        boolean inside = false;
        int n = points.length / 2;
        for (int i = 0, j = n - 1; i < n; j = i++) {
            float xi = points[2 * i], yi = points[2 * i + 1];
            float xj = points[2 * j], yj = points[2 * j + 1];
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) {
                inside = !inside;
            }
        }
        return inside;
    }

    private static boolean near(float a, float b) {
        return Math.abs(a - b) < 0.5f;
    }

    private static boolean sameCorner(float[] a, float[] b) {
        return near(a[0], b[0]) && near(a[1], b[1]);
    }

    /** The colour of the latest filled rectangle under the glyph, if any was drawn before it. */
    private float[] backgroundBehind(TextPosition tp) {
        if (fills.isEmpty()) { // merging always leaves the newest shapes here
            return null;
        }
        try {
            org.apache.pdfbox.util.Matrix matrix = tp.getTextMatrix();
            PDRectangle crop = getCurrentPage().getCropBox();
            // A point just inside the glyph's origin, lifted off the baseline
            float x = matrix.getTranslateX() + crop.getLowerLeftX() + 0.5f;
            float y = matrix.getTranslateY() + crop.getLowerLeftY() + 0.3f * renderedSize(tp);
            for (int i = fills.size() - 1; i >= 0; i--) {
                Fill fill = fills.get(i);
                if (fill.coverOnly()) {
                    continue;
                }
                if (x >= fill.minX() && x <= fill.maxX() && y >= fill.minY() && y <= fill.maxY()) {
                    if (fill.parts() != null) {
                        if (polygonWork > MAX_POLYGON_WORK_PER_PAGE) {
                            return UNKNOWN_BACKGROUND;
                        }
                        for (float[] part : fill.parts()) {
                            polygonWork += part.length / 2;
                        }
                        if (insideCompound(fill.parts(), fill.evenOdd(), x, y)) {
                            return fill.rgb();
                        }
                        // In a hole: whatever is beneath shows through
                        continue;
                    }
                    if (fill.polygon() == null) {
                        return fill.rgb();
                    }
                    if (polygonWork > MAX_POLYGON_WORK_PER_PAGE) {
                        return UNKNOWN_BACKGROUND;
                    }
                    polygonWork += fill.polygon().length / 2;
                    if (insidePolygon(fill.polygon(), x, y)) {
                        return fill.rgb();
                    }
                }
            }
            if (contains(mergedBackground, x, y)) {
                return UNKNOWN_BACKGROUND;
            }
        } catch (Exception e) {
            // no background known
        }
        return null;
    }

    private static final float[] WHITE_PAGE = {1f, 1f, 1f};

    /** Background that reads as the white page: no shape, or one as pale as the text threshold. */
    private static boolean isPageColoured(float[] background) {
        return background != null && contrast(background, WHITE_PAGE) >= MAX_CONTRAST_AGAINST_WHITE;
    }

    /** Near-white text on a white or pale background. */
    private boolean isWhite(TextPosition tp) {
        float[] rgb = characterColors.get(tp);
        if (rgb == null) {
            return false;
        }
        float[] background = characterBackgrounds.get(tp);
        if (background == UNKNOWN_BACKGROUND) {
            // On a gradient, pattern or image: cannot say whether it is readable
            if (contrastAgainstWhite(rgb) < MAX_CONTRAST_AGAINST_WHITE) {
                lightTextOnUnknownBackground = true;
            }
            return false;
        }
        return !isPageColoured(background)
                && contrast(rgb, background != null ? background : WHITE_PAGE) < MAX_CONTRAST_AGAINST_WHITE;
    }

    /** Text the same colour as the coloured shape it sits on (dark on dark, red on red). */
    private boolean matchesColouredBackground(TextPosition tp) {
        float[] rgb = characterColors.get(tp);
        float[] background = characterBackgrounds.get(tp);
        return rgb != null && background != UNKNOWN_BACKGROUND && isPageColoured(background)
                && contrast(rgb, background) < MAX_CONTRAST_AGAINST_WHITE;
    }

    /** True when light text sat on a gradient or image, which this scan cannot judge. */
    boolean hasLightTextOnUnknownBackground() {
        return lightTextOnUnknownBackground;
    }

    /**
     * WCAG contrast ratio of a colour against white, 1 (identical) to 21 (black).
     * Pure white is only the obvious way to hide text on a white page: #F5F5F5 or
     * a pale yellow is just as unreadable and was missed by a fixed cut-off at 0.97
     * on each channel. Judging by contrast also covers coloured near-whites.
     */
    static float contrastAgainstWhite(float[] rgb) {
        return contrast(rgb, WHITE_PAGE);
    }

    /** WCAG contrast ratio between two colours, 1 (identical) to 21. */
    static float contrast(float[] a, float[] b) {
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

    static final String CLIPPED_AWAY = "text clipped out of view";

    /**
     * A glyph on the page but wholly outside the clipping area: the PDF draws
     * it, then paints none of it. Only rectangular clips are followed, kept as
     * their outer box, so a glyph counted here is certainly unpainted. Text off
     * the page altogether is left to the off-page rule and its margin zone.
     */
    private boolean isClippedAway(TextPosition tp) {
        try {
            java.awt.geom.Rectangle2D visible = getGraphicsState().getCurrentClippingPath().getBounds2D();
            PDRectangle crop = getCurrentPage().getCropBox();
            java.awt.geom.Rectangle2D glyph = glyphBox(tp);
            boolean onPage = glyph.intersects(crop.getLowerLeftX(), crop.getLowerLeftY(),
                    crop.getWidth(), crop.getHeight());
            return onPage && !visible.intersects(glyph);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Records where a figure's bounding box lies on the page while it is drawn.
     *
     * A form XObject is cropped to its box. Papers paste in a whole slide and
     * crop it to one diagram, leaving the slide's other labels in the file but
     * out of view, so text cut away this way is judged like the page's margin
     * zone: only an instruction counts.
     */
    @Override
    public void showForm(org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject form) throws IOException {
        java.awt.geom.Rectangle2D box = boxOnPage(form.getBBox(), form.getMatrix());
        if (box != null) {
            formBoxes.addLast(box);
        }
        int openSequences = markedContent.size();
        int openHiddenLayers = hiddenLayersOpen;
        if (isHiddenLayer(form.getOptionalContent())) {
            hiddenLayersOpen++;
        }
        try {
            super.showForm(form);
        } finally {
            if (box != null) {
                formBoxes.removeLast();
            }
            endLayersOpenedInside(openSequences, openHiddenLayers);
        }
    }

    @Override
    public void showTransparencyGroup(org.apache.pdfbox.pdmodel.graphics.form.PDTransparencyGroup group)
            throws IOException {
        java.awt.geom.Rectangle2D box = boxOnPage(group.getBBox(), group.getMatrix());
        if (box != null) {
            formBoxes.addLast(box);
        }
        int openSequences = markedContent.size();
        int openHiddenLayers = hiddenLayersOpen;
        if (isHiddenLayer(group.getOptionalContent())) {
            hiddenLayersOpen++;
        }
        try {
            super.showTransparencyGroup(group);
        } finally {
            if (box != null) {
                formBoxes.removeLast();
            }
            endLayersOpenedInside(openSequences, openHiddenLayers);
        }
    }

    /** A form's marked content ends with the form, even if the form never closes it. */
    private void endLayersOpenedInside(int openSequences, int openHiddenLayers) {
        while (markedContent.size() > openSequences) {
            markedContent.pop();
        }
        hiddenLayersOpen = openHiddenLayers;
    }

    static final String HIDDEN_LAYER = "text on a hidden layer";

    /**
     * Follows the marked-content operators, which PDFTextStripper ignores, to
     * know when text is drawn on a layer that is switched off. A viewer doesn't
     * show such a layer, but its text is extracted like any other.
     */
    private void trackLayers(String operator, List<COSBase> operands) {
        switch (operator) {
            case "BDC" -> {
                boolean hidden = operands.size() >= 2
                        && org.apache.pdfbox.cos.COSName.OC.equals(operands.get(0))
                        && isHiddenLayer(propertiesOf(operands.get(1)));
                markedContent.push(hidden);
                if (hidden) {
                    hiddenLayersOpen++;
                }
            }
            case "BMC" -> markedContent.push(false);
            case "EMC" -> {
                if (!markedContent.isEmpty() && markedContent.pop()) {
                    hiddenLayersOpen--;
                }
            }
            default -> {
                // not marked content
            }
        }
    }

    /** The property list a BDC names in the resources, or gives inline. */
    private org.apache.pdfbox.pdmodel.documentinterchange.markedcontent.PDPropertyList propertiesOf(COSBase operand) {
        try {
            if (operand instanceof org.apache.pdfbox.cos.COSName name && getResources() != null) {
                return getResources().getProperties(name);
            }
            if (operand instanceof org.apache.pdfbox.cos.COSDictionary inline) {
                return org.apache.pdfbox.pdmodel.documentinterchange.markedcontent.PDPropertyList.create(inline);
            }
        } catch (RuntimeException e) {
            // a malformed property list can't be judged
        }
        return null;
    }

    /** True for a layer, or a membership of layers, that a viewer doesn't show. */
    private boolean isHiddenLayer(org.apache.pdfbox.pdmodel.documentinterchange.markedcontent.PDPropertyList properties) {
        try {
            if (properties instanceof org.apache.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentGroup layer) {
                return isOff(layer);
            }
            if (properties instanceof org.apache.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentMembershipDictionary membership) {
                List<Boolean> shown = membership.getOCGs().stream()
                        .filter(org.apache.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentGroup.class::isInstance)
                        .map(layer -> !isOff((org.apache.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentGroup) layer))
                        .toList();
                if (shown.isEmpty()) {
                    return false;
                }
                // The visibility expression (/VE) is approximated by the policy, as PDFBox's renderer does
                org.apache.pdfbox.cos.COSName policy = membership.getVisibilityPolicy();
                boolean visible;
                if (org.apache.pdfbox.cos.COSName.ALL_ON.equals(policy)) {
                    visible = !shown.contains(false);
                } else if (org.apache.pdfbox.cos.COSName.ANY_OFF.equals(policy)) {
                    visible = shown.contains(false);
                } else if (org.apache.pdfbox.cos.COSName.ALL_OFF.equals(policy)) {
                    visible = !shown.contains(true);
                } else {
                    visible = shown.contains(true);
                }
                return !visible;
            }
        } catch (RuntimeException e) {
            // a malformed layer can't be judged
        }
        return false;
    }

    /**
     * Off in the default view, or marked as hidden on screen. Either one is
     * enough, as viewers differ in which they follow.
     */
    private boolean isOff(org.apache.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentGroup layer) {
        if (layer.getRenderState(org.apache.pdfbox.rendering.RenderDestination.VIEW)
                == org.apache.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentGroup.RenderState.OFF) {
            return true;
        }
        org.apache.pdfbox.pdmodel.graphics.optionalcontent.PDOptionalContentProperties layers =
                document == null ? null : document.getDocumentCatalog().getOCProperties();
        return layers != null && !layers.isGroupEnabled(layer);
    }

    /** A form's box in page coordinates, through its own matrix and the current one. */
    private java.awt.geom.Rectangle2D boxOnPage(PDRectangle bbox, org.apache.pdfbox.util.Matrix formMatrix) {
        if (bbox == null) {
            return null;
        }
        org.apache.pdfbox.util.Matrix toPage = org.apache.pdfbox.util.Matrix.concatenate(
                getGraphicsState().getCurrentTransformationMatrix(), formMatrix);
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (float[] corner : new float[][] {{bbox.getLowerLeftX(), bbox.getLowerLeftY()},
                {bbox.getUpperRightX(), bbox.getLowerLeftY()}, {bbox.getLowerLeftX(), bbox.getUpperRightY()},
                {bbox.getUpperRightX(), bbox.getUpperRightY()}}) {
            java.awt.geom.Point2D.Float point = toPage.transformPoint(corner[0], corner[1]);
            minX = Math.min(minX, point.x);
            maxX = Math.max(maxX, point.x);
            minY = Math.min(minY, point.y);
            maxY = Math.max(maxY, point.y);
        }
        return new java.awt.geom.Rectangle2D.Float(minX, minY, maxX - minX, maxY - minY);
    }

    /** True when a glyph lies wholly outside the box of a figure being drawn. */
    private boolean outsideAFormBox(TextPosition tp) {
        if (formBoxes.isEmpty()) {
            return false;
        }
        java.awt.geom.Rectangle2D glyph = glyphBox(tp);
        for (java.awt.geom.Rectangle2D box : formBoxes) {
            if (!box.intersects(glyph)) {
                return true;
            }
        }
        return false;
    }

    /** A box a glyph size around its origin on the page, whichever way the text runs. */
    private java.awt.geom.Rectangle2D glyphBox(TextPosition tp) {
        PDRectangle crop = getCurrentPage().getCropBox();
        org.apache.pdfbox.util.Matrix m = tp.getTextMatrix();
        float x = m.getTranslateX() + crop.getLowerLeftX();
        float y = m.getTranslateY() + crop.getLowerLeftY();
        float size = Math.max(renderedSize(tp), tp.getWidthDirAdj());
        return new java.awt.geom.Rectangle2D.Float(x - size, y - size, 2 * size, 2 * size);
    }

    /**
     * The hidden glyphs of a line, less any that carry straight on from text the
     * reader can see: a table cell clips text too wide for it at its border, and
     * the reader sees it stop there, which is a layout slip, not hiding.
     */
    private static Set<TextPosition> notRunningOn(List<TextPosition> line, Set<TextPosition> hidden) {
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
    private Set<TextPosition> outsideVisiblePage(List<TextPosition> line) {
        Set<TextPosition> outside = Collections.newSetFromMap(new IdentityHashMap<>());
        PDRectangle crop;
        try {
            crop = getCurrentPage().getCropBox();
        } catch (Exception e) {
            return outside;
        }
        // A set by identity, so checking a glyph is constant time on a long line
        Set<TextPosition> inMarginZone = Collections.newSetFromMap(new IdentityHashMap<>());
        List<TextPosition> marginZoneInOrder = new ArrayList<>();
        TextPosition previous = null;
        boolean runningOn = false;
        for (TextPosition tp : line) {
            org.apache.pdfbox.util.Matrix m = tp.getTextMatrix();
            float x = m.getTranslateX();
            float y = m.getTranslateY();
            float margin = Math.max(renderedSize(tp), tp.getWidthDirAdj());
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

    private static boolean isSquashed(TextPosition tp) {
        float height = Math.abs(tp.getYScale());
        // Text too short to read is reported as tiny instead
        if (height <= 0 || isTiny(tp)) {
            return false;
        }
        return Math.abs(tp.getXScale()) / height < SQUASHED_WIDTH_RATIO;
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
    private void addHighlight(Highlight highlight) {
        addHighlight(currentPageIndex, highlight);
    }

    private void addHighlight(int pageIndex, Highlight highlight) {
        // The page is listed even so: it is what gets a preview
        List<Highlight> highlights = highlightsPerPage.computeIfAbsent(pageIndex, k -> new ArrayList<>());
        if (highlights.size() < MAX_HIGHLIGHTS_PER_PAGE && highlight.isFinite()) {
            highlights.add(highlight);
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
        reportInvisibleLines(line -> false);
        return visualObfuscationFindings;
    }

    public Map<Integer, List<Highlight>> getHighlightsPerPage() {
        reportInvisibleLines(line -> false);
        return highlightsPerPage;
    }
}
