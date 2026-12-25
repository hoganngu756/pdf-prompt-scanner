package com.promptscanner.backend.service;

import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingColor;
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingColorN;
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingColorSpace;
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingDeviceCMYKColor;
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingDeviceGrayColor;
import org.apache.pdfbox.contentstream.operator.color.SetNonStrokingDeviceRGBColor;
import org.apache.pdfbox.contentstream.operator.state.SetLineCapStyle;
import org.apache.pdfbox.contentstream.operator.state.SetLineJoinStyle;
import org.apache.pdfbox.contentstream.operator.state.SetLineMiterLimit;
import org.apache.pdfbox.contentstream.operator.state.SetLineWidth;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType3CharProc;
import org.apache.pdfbox.pdmodel.font.PDType3Font;
import org.apache.pdfbox.pdmodel.graphics.blend.BlendMode;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDTransparencyGroup;
import org.apache.pdfbox.pdmodel.graphics.state.RenderingMode;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotation;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.apache.pdfbox.util.Matrix;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Shape;
import java.awt.geom.AffineTransform;
import java.awt.geom.NoninvertibleTransformException;
import java.awt.geom.Rectangle2D;
import java.io.IOException;
import java.io.StringWriter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Extracts a document's text, and judges each line as it is written: whether a
 * reader could see it, and whether a wording rule matches it.
 *
 * This class follows PDFBox through the page and makes the decision. What it
 * decides on is kept by the classes it hands each operator and glyph to:
 * {@link PathTracker} and {@link PaintedShapes} (what is under and over the
 * text), {@link ClippedText}, {@link HiddenLayers} and {@link SlantedText}.
 */
public class HighlightingTextStripper extends PDFTextStripper {

    private static final Logger log = LoggerFactory.getLogger(HighlightingTextStripper.class);

    private final Map<TextPosition, float[]> characterColors = new IdentityHashMap<>();

    /** Glyphs painted with a rendering mode that draws nothing (Tr 3 / Tr 7). */
    private final Set<TextPosition> invisibleModeGlyphs =
            Collections.newSetFromMap(new IdentityHashMap<>());

    /** Glyphs on the page but wholly outside a clip the content set, so none of them is painted. */
    private final Set<TextPosition> clippedGlyphs =
            Collections.newSetFromMap(new IdentityHashMap<>());

    /** Glyphs cut away by the bounding box of the figure (form XObject) drawing them. */
    private final Set<TextPosition> croppedGlyphs =
            Collections.newSetFromMap(new IdentityHashMap<>());

    /** Glyphs drawn on a layer (optional content group) that is switched off. */
    private final Set<TextPosition> hiddenLayerGlyphs =
            Collections.newSetFromMap(new IdentityHashMap<>());

    /** Glyphs painted with an effectively transparent fill alpha. */
    private final Set<TextPosition> transparentGlyphs =
            Collections.newSetFromMap(new IdentityHashMap<>());

    /** Colour of the filled shape behind each glyph, when one was drawn before it. */
    private final Map<TextPosition, float[]> characterBackgrounds = new IdentityHashMap<>();
    private boolean lightTextOnUnknownBackground = false;
    private int currentPageIndex = 0;

    /** While a slanted line is written: the glyph on the page behind each levelled one. */
    private final Map<TextPosition, TextPosition> slantedOriginals = new IdentityHashMap<>();

    private static final String INVISIBLE_MODE = "invisible text rendering mode (Tr 3)";
    private static final String CLIPPED_AWAY = "text clipped out of view";
    private static final String HIDDEN_LAYER = "text on a hidden layer";

    /** Words with a letter in them that covered text needs to be reported. */
    private static final int MIN_COVERED_WORDS = 3;

    /** Fill alpha at or below this is invisible to a reader but still extractable. */
    private static final float TRANSPARENT_ALPHA = 0.05f;

    /**
     * Letters or digits a wholly hidden line needs to be reported. One character
     * says nothing: it was the "!" of a warning icon or the number on a badge,
     * drawn over a shape this scan cannot see (a glyph from a symbol font).
     */
    private static final int MIN_HIDDEN_LINE_ALNUM = 2;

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
    private int trackedGlyphs = 0;
    private boolean glyphCapReported = false;

    /** Time allowed for extracting the whole document. */
    static final Duration TIME_LIMIT = Duration.ofSeconds(15);
    private final OperatorBudget budget;
    private int incompletePages = 0;
    private final Map<Integer, Integer> pageStarts = new LinkedHashMap<>();

    private final PageMarks marks = new PageMarks();
    private final HiddenTextReport hiddenText = new HiddenTextReport(marks);
    private final RuleHighlighter highlighter;
    private final OverlaidText overlaid = new OverlaidText();
    private final GlyphInk glyphInk = new GlyphInk(this::inkOfType3);
    private final PaintedShapes painted = new PaintedShapes(this);
    private final PathTracker paths = new PathTracker(this, painted);
    private final ClippedText clipping = new ClippedText(this);
    private final HiddenLayers layers = new HiddenLayers(this, () -> document);

    /**
     * Where content that is not the page's own is being followed instead: the
     * drawing of a Type 3 glyph, or an annotation. Null while on the page.
     */
    private Aside aside;
    /** How deep an aside may lead to another: a glyph can be drawn with other glyphs, even itself. */
    private static final int MAX_ASIDE_DEPTH = 3;

    private record Aside(PathTracker paths, PaintedShapes shapes, int depth) {}

    HighlightingTextStripper(List<Pattern> highlightPatterns, OperatorBudget budget) throws IOException {
        this.highlighter = new RuleHighlighter(highlightPatterns, marks);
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
        addOperator(new SetLineWidth(this));
        addOperator(new SetLineCapStyle(this));
        addOperator(new SetLineJoinStyle(this));
        addOperator(new SetLineMiterLimit(this));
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
        if (aside != null) {
            aside.paths().track(operator.getName(), operands);
            super.processOperator(operator, operands);
            return;
        }
        paths.track(operator.getName(), operands);
        layers.track(operator.getName(), operands);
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
        highlighter.startPage();
        painted.startPage();
        overlaid.startPage();
        glyphInk.startPage();
        paths.startPage();
        clipping.startPage();
        layers.startPage();
        characterColors.clear();
        characterBackgrounds.clear();
        invisibleModeGlyphs.clear();
        transparentGlyphs.clear();
        clippedGlyphs.clear();
        croppedGlyphs.clear();
        hiddenLayerGlyphs.clear();
        trackedGlyphs = 0;
        glyphCapReported = false;
    }

    @Override
    protected void processTextPosition(TextPosition text) {
        if (aside != null) {
            // Not read here, but it covers what it is drawn on like any shape
            Shape glyph = coveringInkOf(text);
            if (glyph != null) {
                Rectangle2D ink = glyph.getBounds2D();
                PDRectangle crop = getCurrentPage().getCropBox();
                aside.shapes().addFill(new PaintedShapes.Fill(
                        (float) ink.getMinX() + crop.getLowerLeftX(), (float) ink.getMinY() + crop.getLowerLeftY(),
                        (float) ink.getMaxX() + crop.getLowerLeftX(), (float) ink.getMaxY() + crop.getLowerLeftY(),
                        PaintedShapes.UNKNOWN_BACKGROUND, null).asCover());
            }
            return;
        }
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

        float[] rgb = Contrast.ofFill(getGraphicsState());
        if (rgb != null) {
            characterColors.put(text, rgb);
        }
        painted.glyphDrawn(text);
        if (!overlaid.glyphDrawn(text, coveringInkOf(text), rgb)) {
            painted.leaveUnchecked();
        }
        float[] background = painted.backgroundBehind(text);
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

        if (layers.isDrawingHidden()) {
            hiddenLayerGlyphs.add(text);
        }

        if (clipping.isClippedAway(text)) {
            (clipping.outsideAFormBox(text) ? croppedGlyphs : clippedGlyphs).add(text);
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
        Predicate<TextPosition> drawn = invisible.negate();
        Predicate<TextPosition> transparent = drawn.and(transparentGlyphs::contains);
        Predicate<TextPosition> white = drawn.and(this::isWhite);
        Predicate<TextPosition> sameAsBackground = drawn.and(this::matchesColouredBackground);
        Predicate<TextPosition> tiny = HiddenGlyphs::isTiny;
        // An OCR layer is fitted to its words however narrow; it is judged against OCR instead
        Predicate<TextPosition> squashed = drawn.and(HiddenGlyphs::isSquashed);
        Predicate<TextPosition> offPage = HiddenGlyphs.outsideVisiblePage(textPositions, getCurrentPage())::contains;
        Set<TextPosition> clippedHere = HiddenGlyphs.notRunningOn(textPositions, clippedGlyphs);
        // Cut away by a figure's crop: counted only when it reads as an instruction
        List<TextPosition> cropped = textPositions.stream().filter(croppedGlyphs::contains).toList();
        if (!cropped.isEmpty() && PdfStructureScanner.looksInstructional(HiddenGlyphs.textOf(List.of(cropped)))) {
            clippedHere.addAll(cropped);
        }
        Predicate<TextPosition> clipped = clippedHere::contains;
        // On a layer that is off: counted only when it reads as an instruction,
        // as watermarks and alternative languages are kept on such layers
        List<TextPosition> layered = textPositions.stream().filter(hiddenLayerGlyphs::contains).toList();
        boolean layerInstructs = !layered.isEmpty()
                && PdfStructureScanner.looksInstructional(HiddenGlyphs.textOf(List.of(layered)));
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
                new Mechanism(HiddenGlyphs.OUTSIDE_PAGE, offPage),
                new Mechanism(CLIPPED_AWAY, clipped),
                new Mechanism(HIDDEN_LAYER, onHiddenLayer),
                new Mechanism(HiddenGlyphs.SQUASHED, squashed));
        boolean saysSomething = text.codePoints().filter(Character::isLetterOrDigit).count()
                >= MIN_HIDDEN_LINE_ALNUM;
        for (Mechanism mechanism : mechanisms) {
            if (saysSomething && HiddenGlyphs.majorityOf(textPositions, mechanism.hidden())) {
                reasons.add(mechanism.name());
                wholeLine = true;
                continue;
            }
            List<List<TextPosition>> runs = HiddenGlyphs.hiddenRuns(textPositions, mechanism.hidden());
            if (!runs.isEmpty()) {
                reasons.add(mechanism.name());
                runs.forEach(hiddenGlyphs::addAll);
            }
        }

        // Tiny text has no whole-line rule: a line of footnote-sized text is
        // usually a footnote, and only a stretch long enough to say something
        // is worth reporting.
        List<List<TextPosition>> tinyRuns = HiddenGlyphs.hiddenRuns(textPositions, tiny);
        if (!tinyRuns.isEmpty()) {
            float minSizeFound = Float.MAX_VALUE;
            for (List<TextPosition> run : tinyRuns) {
                for (TextPosition tp : run) {
                    minSizeFound = Math.min(minSizeFound, GlyphGeometry.renderedSize(tp));
                }
                hiddenGlyphs.addAll(run);
            }
            reasons.add(String.format("tiny text (size %.1fpt)", minSizeFound));
        }

        // Covered by something drawn later: held back until a drawing of the
        // page shows whether the cover really hides it (see CoveredTextCheck)
        if (!wholeLine && saysSomething) {
            holdCoveredText(text, textPositions, drawn.and(tp -> !hiddenGlyphs.contains(tp)
                    && (overlaid.isCovered(tp) || painted.isCoveredLater(tp))));
        }

        if (!reasons.isEmpty()) {
            // Quote and highlight only the hidden part when the rest of the line
            // is readable, rather than presenting the visible words as hidden.
            List<List<TextPosition>> hiddenParts = wholeLine
                    ? List.of(textPositions)
                    : HiddenGlyphs.hiddenRuns(textPositions, hiddenGlyphs::contains, 1);
            String trimmedText = wholeLine ? text.trim() : HiddenGlyphs.textOf(hiddenParts);
            // Both lists are serialised into the scan response, so a document made of
            // hidden runs would otherwise amplify a small upload into a multi-megabyte
            // body -- expensive to build, and enough to hang the browser rendering it.
            boolean onlyInvisible = reasons.size() == 1 && reasons.get(0).equals(INVISIBLE_MODE);
            List<TextPosition> glyphs = hiddenParts.stream().flatMap(List::stream).toList();
            boolean heldBack = !trimmedText.isEmpty() && onlyInvisible && hiddenText.holdInvisible(
                    () -> lineOf(glyphs, trimmedText, "Hidden text via " + INVISIBLE_MODE, invisible,
                            HiddenGlyphs.overlaps(glyphs)));
            if (!heldBack && !trimmedText.isEmpty() && hiddenText.report(
                    "Hidden text via " + String.join(" + ", reasons), currentPageIndex, trimmedText)) {
                marks.addHighlight(currentPageIndex, PageMarks.highlightOf(glyphs, getCurrentPage()));
                glyphs.stream().filter(invisible.or(transparent).or(white).or(sameAsBackground))
                        .forEach(tp -> marks.addRevealed(currentPageIndex, PageMarks.revealedGlyph(tp, getCurrentPage())));
            }
        }

        highlighter.collect(textPositions);
    }

    @Override
    protected void writePage() throws IOException {
        followAnnotations();
        SlantedText.writePage(charactersByArticle, slantedOriginals, super::writePage);
    }

    @Override
    protected void writePageEnd() throws IOException {
        super.writePageEnd();
        highlighter.separate("\n");
    }

    @Override
    protected void writeWordSeparator() throws IOException {
        super.writeWordSeparator();
        highlighter.separate(" ");
    }

    @Override
    protected void writeLineSeparator() throws IOException {
        super.writeLineSeparator();
        highlighter.separate("\n");
    }

    @Override
    protected void endPage(PDPage page) throws IOException {
        highlighter.highlightMatches(page, currentPageIndex);
        super.endPage(page);
    }

    /** The box around what the glyph paints, or null when it is too faint, or not drawn, to hide anything. */
    private Shape coveringInkOf(TextPosition text) {
        RenderingMode mode = getGraphicsState().getTextState().getRenderingMode();
        boolean fills = mode == null || mode.isFill();
        double alpha = fills ? getGraphicsState().getNonStrokeAlphaConstant() : getGraphicsState().getAlphaConstant();
        if ((!fills && !mode.isStroke()) || alpha < PathTracker.OPAQUE_ALPHA) {
            return null;
        }
        return glyphInk.boxOf(text);
    }

    /** Runs a Type 3 glyph's own drawing instructions to see what it paints. */
    private Rectangle2D inkOfType3(PDType3Font font, int code) throws IOException {
        PDType3CharProc drawing = font.getCharProc(code);
        int depth = aside == null ? 1 : aside.depth() + 1;
        if (drawing == null || depth > MAX_ASIDE_DEPTH) {
            return null;
        }
        PaintedShapes shapes = new PaintedShapes(this);
        // Undoes the font's own scale, so that one of the glyph's units is a point
        AffineTransform unscaled;
        try {
            unscaled = font.getFontMatrix().createAffineTransform().createInverse();
        } catch (NoninvertibleTransformException e) {
            return null;
        }
        follow(new Aside(new PathTracker(this, shapes), shapes, depth),
                () -> processType3Stream(drawing, new Matrix(unscaled)));
        float[] box = shapes.bounds();
        return box == null ? null : new Rectangle2D.Float(box[0], box[1], box[2] - box[0], box[3] - box[1]);
    }

    @FunctionalInterface
    private interface Drawing {
        void run() throws IOException;
    }

    private void follow(Aside content, Drawing drawing) throws IOException {
        Aside outer = aside;
        aside = content;
        try {
            drawing.run();
        } finally {
            aside = outer;
        }
    }

    /** Whether the annotation being followed is in a group blended into the page as ink is. */
    private boolean multipliedGroup;

    private boolean isMultiplied() {
        BlendMode blend = getGraphicsState().getBlendMode();
        return multipliedGroup || blend == BlendMode.MULTIPLY || blend == BlendMode.DARKEN;
    }

    /**
     * Adds what annotations paint: stamps, comments, form fields and the like are
     * drawn over the page once all of its own content is, so they can hide text.
     */
    private void followAnnotations() throws IOException {
        if (trackedGlyphs == 0) {
            return;
        }
        try {
            for (PDAnnotation annotation : getCurrentPage().getAnnotations()) {
                if (annotation.isHidden() || annotation.isNoView() || annotation.getRectangle() == null) {
                    continue;
                }
                if (annotation.getNormalAppearanceStream() != null) {
                    follow(new Aside(new PathTracker(this, painted, this::isMultiplied), painted, 1),
                            () -> showAnnotation(annotation));
                } else if (DRAWN_BY_VIEWERS.contains(String.valueOf(annotation.getSubtype()))) {
                    PDRectangle r = annotation.getRectangle();
                    painted.addFill(new PaintedShapes.Fill(r.getLowerLeftX(), r.getLowerLeftY(),
                            r.getUpperRightX(), r.getUpperRightY(), PaintedShapes.UNKNOWN_BACKGROUND, null).asCover());
                }
            }
        } catch (OperatorBudget.Exceeded | IOException e) {
            log.warn("Page {}: its annotations could not all be followed.", getCurrentPageNo());
            painted.leaveUnchecked();
        }
    }

    /** Annotations a viewer draws itself when the file doesn't say how they look. */
    private static final Set<String> DRAWN_BY_VIEWERS = Set.of("Square", "Circle", "Polygon", "Ink", "Line", "FreeText");

    private void holdCoveredText(String line, List<TextPosition> glyphs, Predicate<TextPosition> covered) {
        if (glyphs.stream().noneMatch(covered)) {
            return;
        }
        for (List<TextPosition> text : overlaid.asDrawn(glyphs)) {
            boolean whole = HiddenGlyphs.majorityOf(text, covered);
            for (List<TextPosition> part : whole ? List.of(text) : HiddenGlyphs.hiddenRuns(text, covered)) {
                if (!hiddenText.hasRoomForCovered()) {
                    continue;
                }
                String quoted = whole && text.size() == glyphs.size()
                        ? line.trim() : HiddenGlyphs.textOf(List.of(part));
                // Figures leave labels under what is drawn over them: the tick
                // numbers of a plot panel stacked beneath the next, a stray copy
                // of a box's title. An instruction needs a sentence.
                if (HiddenGlyphs.wordsIn(quoted) >= MIN_COVERED_WORDS) {
                    hiddenText.holdCovered(lineOf(part, quoted, HiddenTextReport.COVERED, tp -> true, false));
                }
            }
        }
    }

    /** A line to hold back, on the page being read. */
    private HiddenTextReport.InvisibleLine lineOf(List<TextPosition> glyphs, String text, String description,
                                                  Predicate<TextPosition> toReveal, boolean overlapping) {
        PDPage page = getCurrentPage();
        return new HiddenTextReport.InvisibleLine(currentPageIndex, PageMarks.highlightOf(glyphs, page), text,
                description, glyphs.stream().filter(toReveal).map(tp -> PageMarks.revealedGlyph(tp, page)).toList(),
                overlapping, GlyphGeometry.drawnOf(glyphs, page));
    }

    /** One way of hiding a glyph, named for the report. */
    private record Mechanism(String name, Predicate<TextPosition> hidden) {}

    /** Near-white text on a white or pale background. */
    private boolean isWhite(TextPosition tp) {
        float[] rgb = characterColors.get(tp);
        if (rgb == null) {
            return false;
        }
        float[] background = characterBackgrounds.get(tp);
        if (background == PaintedShapes.UNKNOWN_BACKGROUND) {
            // On a gradient, pattern or image: cannot say whether it is readable
            if (Contrast.againstWhite(rgb) < Contrast.UNREADABLE) {
                lightTextOnUnknownBackground = true;
            }
            return false;
        }
        return !Contrast.isPageColoured(background)
                && Contrast.between(rgb, background != null ? background : Contrast.WHITE_PAGE) < Contrast.UNREADABLE;
    }

    /** Text the same colour as the coloured shape it sits on (dark on dark, red on red). */
    private boolean matchesColouredBackground(TextPosition tp) {
        float[] rgb = characterColors.get(tp);
        float[] background = characterBackgrounds.get(tp);
        return rgb != null && background != PaintedShapes.UNKNOWN_BACKGROUND && Contrast.isPageColoured(background)
                && Contrast.between(rgb, background) < Contrast.UNREADABLE;
    }

    /** True when light text sat on a gradient or image, which this scan cannot judge. */
    boolean hasLightTextOnUnknownBackground() {
        return lightTextOnUnknownBackground;
    }

    @Override
    public void showForm(PDFormXObject form) throws IOException {
        Runnable leaveBox = clipping.enterForm(form);
        Runnable leaveLayer = layers.enterForm(form.getOptionalContent());
        try {
            super.showForm(form);
        } finally {
            leaveBox.run();
            leaveLayer.run();
        }
    }

    @Override
    public void showTransparencyGroup(PDTransparencyGroup group) throws IOException {
        boolean outerMultiplied = multipliedGroup;
        multipliedGroup = isMultiplied();
        Runnable leaveBox = clipping.enterForm(group);
        Runnable leaveLayer = layers.enterForm(group.getOptionalContent());
        try {
            super.showTransparencyGroup(group);
        } finally {
            multipliedGroup = outerMultiplied;
            leaveBox.run();
            leaveLayer.run();
        }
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
        hiddenText.reportPage(String.format(
                "Abnormal glyph volume — over %,d text-drawing operations on a single page. "
                        + "Analysis of this page was truncated, and content beyond that point "
                        + "was not examined.",
                MAX_TRACKED_GLYPHS_PER_PAGE), currentPageIndex);
    }

    /** The hidden text found, which the lines held back are added to as they are settled. */
    HiddenTextReport getHiddenText() {
        return hiddenText;
    }

    /** Pages where the search for covered text ran out of its work budget. */
    int getPagesNotCheckedForCover() {
        return painted.getPagesNotCheckedForCover();
    }
}
