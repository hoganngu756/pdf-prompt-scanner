package com.promptscanner.backend.service;

import com.promptscanner.backend.dto.Finding;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The hidden text found in a document, and the lines that may turn out not to
 * be hidden: those are held back until the caller has compared them with the
 * page as it is drawn.
 */
final class HiddenTextReport {

    private final PageMarks marks;
    private final List<Finding> findings = new ArrayList<>();

    /** Ceiling on reported hidden-text runs, mirroring PdfStructureScanner's caps. */
    private static final int MAX_VISUAL_FINDINGS = 200;

    /** Findings are display strings; the quoted run is trimmed to keep them bounded. */
    private static final int MAX_FINDING_TEXT_CHARS = 500;

    HiddenTextReport(PageMarks marks) {
        this.marks = marks;
    }

    /**
     * A line hidden only by rendering mode 3, held back from the report. Such
     * text is also how a searchable copy is laid over what the page draws: the
     * OCR layer of a scan, or figure labels turned into outlines. The caller
     * can compare it with the page as drawn before it is reported.
     *
     * @param highlight   the area to mark if it is reported
     * @param text        what it says
     * @param overlapping whether two invisible texts were drawn over each other
     *                    there, which no OCR layer does: sorted by position their
     *                    letters interleave, and a tool reading in drawing order
     *                    sees each one whole
     * @param drawn       where it sits in a drawing of the page
     */
    record InvisibleLine(int pageIndex, PageMarks.Highlight highlight, String text, String description,
                         List<PageMarks.RevealedGlyph> glyphs, boolean overlapping, GlyphGeometry.Drawn drawn) {}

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
            if (isVisibleCopy.test(line) || !report(line.description(), line.pageIndex(), line.text())) {
                continue;
            }
            marks.addHighlight(line.pageIndex(), line.highlight());
            line.glyphs().forEach(glyph -> marks.addRevealed(line.pageIndex(), glyph));
        }
        invisibleLines.clear();
    }

    static final String COVERED = "Hidden text via text covered by something drawn over it";

    /** Lines held back for a drawing of the page; past this, the rest are reported as not checked. */
    private static final int MAX_COVERED_LINES = 500;
    private final List<InvisibleLine> coveredLines = new ArrayList<>();
    private int coveredLinesDropped = 0;

    /**
     * Text with an opaque shape, image or other text painted over it after it
     * was drawn, on the page or by an annotation.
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

    /**
     * Adds lines to those compared with what the page shows before they are
     * reported, as invisible text is: a scan's text layer with the page image
     * drawn over it is a copy of what the reader sees, not hidden text.
     */
    void holdForComparison(List<InvisibleLine> lines) {
        for (InvisibleLine line : lines) {
            if (invisibleLinesReported || invisibleLines.size() >= MAX_INVISIBLE_LINES) {
                if (report(line.description(), line.pageIndex(), line.text())) {
                    marks.addHighlight(line.pageIndex(), line.highlight());
                }
            } else {
                invisibleLines.add(line);
            }
        }
    }

    private static String truncate(String value) {
        return value.length() <= MAX_FINDING_TEXT_CHARS
                ? value
                : value.substring(0, MAX_FINDING_TEXT_CHARS) + "…";
    }

    /** Holds back a line hidden only by rendering mode 3; false when there is no room to. */
    boolean holdInvisible(Supplier<InvisibleLine> line) {
        if (invisibleLinesReported || invisibleLines.size() >= MAX_INVISIBLE_LINES) {
            return false;
        }
        invisibleLines.add(line.get());
        return true;
    }

    /** Whether another covered line can be held back; counts one as not checked if not. */
    boolean hasRoomForCovered() {
        if (coveredLines.size() >= MAX_COVERED_LINES) {
            coveredLinesDropped++;
            return false;
        }
        return true;
    }

    void holdCovered(InvisibleLine line) {
        coveredLines.add(line);
    }

    boolean isFull() {
        return findings.size() >= MAX_VISUAL_FINDINGS;
    }

    /** Reports hidden text straight away, unless there are findings enough. */
    boolean report(String description, int pageIndex, String text) {
        if (isFull()) {
            return false;
        }
        findings.add(Finding.quoting(description, "Page " + (pageIndex + 1), truncate(text)));
        return true;
    }

    /** Reports something about a page that has no text to quote. */
    void reportPage(String description, int pageIndex) {
        if (!isFull()) {
            findings.add(Finding.at(description, "Page " + (pageIndex + 1)));
        }
    }

    /** What was found, with any line still held back. */
    List<Finding> getFindings() {
        reportInvisibleLines(line -> false);
        return findings;
    }

    Map<Integer, List<PageMarks.Highlight>> getHighlightsPerPage() {
        reportInvisibleLines(line -> false);
        return marks.getHighlightsPerPage();
    }

    Map<Integer, List<PageMarks.RevealedGlyph>> getRevealedPerPage() {
        reportInvisibleLines(line -> false);
        return marks.getRevealedPerPage();
    }
}
