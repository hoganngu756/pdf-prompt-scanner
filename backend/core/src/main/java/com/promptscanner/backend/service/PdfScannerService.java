package com.promptscanner.backend.service;

import com.promptscanner.backend.config.ScannerSettings;
import com.promptscanner.backend.dto.Finding;
import com.promptscanner.backend.util.UnpackLimit;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.regex.Pattern;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Extracts everything analysable from an uploaded PDF: page text, OCR of embedded
 * images, hidden-surface content, and highlighted page previews.
 *
 * This class knows nothing about heuristic rules: the words to highlight are
 * passed in by the caller, so extraction can be tested in isolation.
 */
@Service
public class PdfScannerService {

    private static final Logger log = LoggerFactory.getLogger(PdfScannerService.class);

    /**
     * Ceiling on the page text handed to the analysis layers.
     *
     * Page count and upload size are both capped, but neither bounds the text a
     * document yields: a 510 KB file of stacked runs produced 7.2 million
     * characters and 15.6 seconds of CPU, since deflate lets a small upload buy a
     * very large content stream. That text then reaches the regex engine and the
     * Gemini prompt, so it is bounded here at the source.
     */
    static final int MAX_PAGE_TEXT_CHARS = 1_000_000;

    /**
     * Separate ceilings for the metadata/annotation and OCR sections. Each section
     * is bounded on its own so that padding the page text can never push the
     * hidden surfaces out of what the analysis layers see.
     */
    static final int MAX_SURFACE_TEXT_CHARS = 200_000;

    private final PdfStructureScanner structureScanner;
    private final PdfPreviewRenderer previewRenderer;
    private final HiddenLineCheck hiddenLineCheck;
    private final ImageOcr imageOcr;
    private final ScannerSettings settings;

    PdfScannerService(PdfStructureScanner structureScanner, PdfPreviewRenderer previewRenderer, OcrReader reader,
                      ScannerSettings settings) {
        this.structureScanner = structureScanner;
        this.previewRenderer = previewRenderer;
        this.hiddenLineCheck = new HiddenLineCheck(previewRenderer, reader, settings);
        this.imageOcr = new ImageOcr(reader, settings);
        this.settings = settings;
        UnpackLimit.install();
    }

    public record PdfData(
        String extractedText,
        List<String> previewImagesBase64,
        List<Finding> visualObfuscationFindings,
        /** Findings from document structure: metadata, annotations, active content. */
        List<Finding> structureFindings,
        /** 1-based page numbers matching previewImagesBase64 by index. Only flagged
         *  pages are rendered, so these are not contiguous and must not be inferred
         *  from list position. */
        List<Integer> previewPageNumbers,
        /** 1-based numbers of pages that were to be shown but could not be drawn. */
        List<Integer> previewsSkipped,
        /** 1-based numbers of flagged pages past the most that are shown. */
        List<Integer> previewsPastLimit,
        /** Content that was extracted but not analysed in full. Non-empty means the
         *  scan cannot vouch for the whole document. */
        List<String> limitations,
        /** The extracted text split by where it came from, for locating matches. */
        List<TextSection> textSections,
        /** Some of the limitations come from the scan's time or count limits,
         *  which the command-line tool lifts, rather than from the file itself. */
        boolean limitsReached
    ) {}

    /**
     * @param highlightPatterns what to highlight in the rendered previews.
     */
    public PdfData processPdf(byte[] pdf, List<Pattern> highlightPatterns) throws IOException {
        UnpackLimit.startScan();
        try {
            return readDocument(pdf, highlightPatterns);
        } catch (OutOfMemoryError e) {
            // What the limits below did not foresee. Everything the scan held is free again by now.
            log.warn("Ran out of memory on a {} byte file, at {}", pdf.length,
                    e.getStackTrace().length == 0 ? "an unknown place" : e.getStackTrace()[0]);
            throw new ScanLimitException("This PDF needs more memory to scan than is available here.");
        } catch (StackOverflowError e) {
            log.warn("Ran out of stack on a {} byte file, at {}", pdf.length,
                    e.getStackTrace().length == 0 ? "an unknown place" : e.getStackTrace()[0]);
            throw new UnscannableFileException(
                    "This PDF could not be read: its contents are nested too deep. It may be damaged.");
        }
    }

    private PdfData readDocument(byte[] pdf, List<Pattern> highlightPatterns) throws IOException {
        try (PDDocument document = load(pdf)) {
            if (PageList.rebuild(document) == 0) {
                throw new UnscannableFileException("This PDF has no pages to scan. It may be damaged.");
            }
            refuseIfTooLong(document);
            ScanTime time = ScanTime.start(settings.scan());
            ScanGaps gaps = new ScanGaps();
            // First, as anything below may use what this takes out
            int emptied = HeavyStreams.empty(document, time::isOver);
            if (emptied > 0) {
                log.warn("Emptied {} streams: too much memory needed to use them.", emptied);
            }
            // Before anything needs a colour, which every check below may
            int removed = ColourFormulas.removeCostly(document, time::isOver);
            if (removed > 0) {
                log.warn("Took {} colour formulas out of use: too costly to work out.", removed);
                gaps.add("Some colours are defined by formulas too complex to work out, so text hidden by its "
                        + "colour may have been missed.");
            }
            StringBuilder text = new StringBuilder();
            List<TextSection> sections = new ArrayList<>();

            HiddenTextReport hiddenText = readPages(document, highlightPatterns, time, text, sections, gaps);

            // Metadata, annotations and bookmarks never appear in the page content
            // stream, so they are recovered separately and appended.
            PdfStructureScanner.StructureData structure = structureScanner.scan(document,
                    time.forCheck(settings.scan().appearanceTimeLimit()));
            if (!structure.hiddenText().isBlank()) {
                append(text, "DOCUMENT METADATA & ANNOTATIONS", structure.hiddenText(),
                        "Metadata and annotation text", gaps);
            }
            gaps.addAll(structure.limitations());
            sections.addAll(structure.sections());

            ImageOcr.Result ocr = imageOcr.read(document, structure.formPictures(), time);
            gaps.addAll(ocr.limitations());
            sections.addAll(ocr.sections());
            if (!ocr.text().isEmpty()) {
                append(text, "OCR EXTRACTED TEXT", ocr.text(), "OCR text", gaps);
            }

            PdfPreviewRenderer.Previews previews = settings.scan().previews()
                    ? previewRenderer.render(document, hiddenText.getHighlightsPerPage(),
                            hiddenText.getRevealedPerPage(), time)
                    : new PdfPreviewRenderer.Previews(List.of(), List.of(), List.of(), List.of());

            // Last, as things are unpacked all the way through
            if (emptied > 0 || UnpackLimit.wasReached()) {
                gaps.add("Some of this file's content would take too much memory or time to read, so it was left out.");
            }
            return new PdfData(text.toString(), previews.imagesBase64(), hiddenText.getFindings(),
                    structure.findings(), previews.pageNumbers(), previews.skippedPages(),
                    previews.pagesPastLimit(), gaps.limitations(), sections,
                    gaps.limitsReached() || ocr.limitsReached());
        }
    }

    private void refuseIfTooLong(PDDocument document) {
        int maxPages = settings.scan().maxPages();
        if (maxPages > 0 && document.getNumberOfPages() > maxPages) {
            throw new ScanLimitException("PDF exceeds maximum allowed page count of " + maxPages
                    + " pages (found " + document.getNumberOfPages() + ").");
        }
    }

    /** Reads the text of every page, and settles which of it a reader cannot see. */
    private HiddenTextReport readPages(PDDocument document, List<Pattern> highlightPatterns, ScanTime time,
                                       StringBuilder text, List<TextSection> sections, ScanGaps gaps)
            throws IOException {
        OperatorBudget budget = new OperatorBudget(time.forCheck(settings.scan().textTimeLimit()));
        HighlightingTextStripper stripper = new HighlightingTextStripper(highlightPatterns, budget);
        stripper.setSortByPosition(true);
        String pageText = bounded(stripper.getText(document), MAX_PAGE_TEXT_CHARS, "Page text", gaps);
        text.append(pageText);
        sections.addAll(pageSections(pageText, stripper.getPageStarts()));

        int incomplete = stripper.getIncompletePages();
        if (incomplete > 0) {
            String limitation = String.format(
                    "Text on %,d %s was not fully extracted because the content is too complex to process.",
                    incomplete, incomplete == 1 ? "page" : "pages");
            // Out of time, rather than a page that asks for too much work
            if (budget.isOutOfTime()) {
                gaps.addFromLimit(limitation);
            } else {
                gaps.add(limitation);
            }
        }
        if (stripper.hasLightTextOnUnknownBackground()) {
            gaps.add("Light text over a gradient, pattern, image or very detailed drawing was not checked "
                    + "for hiding: its background colour could not be worked out.");
        }

        HiddenTextReport hiddenText = stripper.getHiddenText();
        hiddenLineCheck.checkCovered(document, hiddenText, time, gaps);
        int uncheckedForCover = stripper.getPagesNotCheckedForCover();
        if (uncheckedForCover > 0) {
            gaps.add(String.format("%,d %s too much drawn on %s to check fully for text hidden beneath them.",
                    uncheckedForCover, uncheckedForCover == 1 ? "page has" : "pages have",
                    uncheckedForCover == 1 ? "it" : "them"));
        }
        // After the covered lines, as those found hidden are compared here too
        hiddenLineCheck.checkInvisible(document, hiddenText, time, gaps);
        return hiddenText;
    }

    /** Adds a section found outside the page text, cut to its own ceiling. */
    private static void append(StringBuilder text, String heading, String section, String name, ScanGaps gaps) {
        text.append("\n\n--- ").append(heading).append(" ---\n")
                .append(bounded(section, MAX_SURFACE_TEXT_CHARS, name, gaps));
    }

    /** Splits the page text at the offsets where each page began. */
    static List<TextSection> pageSections(String text, Map<Integer, Integer> pageStarts) {
        List<TextSection> sections = new ArrayList<>();
        List<Map.Entry<Integer, Integer>> starts = new ArrayList<>(pageStarts.entrySet());
        for (int i = 0; i < starts.size(); i++) {
            int from = Math.min(starts.get(i).getValue(), text.length());
            int to = i + 1 < starts.size() ? Math.min(starts.get(i + 1).getValue(), text.length()) : text.length();
            if (to > from) {
                sections.add(new TextSection("Page " + starts.get(i).getKey(), text.substring(from, to)));
            }
        }
        return sections;
    }

    /**
     * Parses the upload, turning a file PDFBox cannot open into a client error.
     *
     * A file that is not a PDF, is damaged beyond repair, or needs a password is
     * a problem with the upload, not with the server. Left alone these surfaced
     * as 500s with a stack trace logged at ERROR, which told the user nothing
     * and let anyone fill the error log by uploading junk.
     *
     * Only the load is wrapped: an IOException later in the scan still means
     * something went wrong on our side and should stay a 500.
     */
    private static PDDocument load(byte[] bytes) throws IOException {
        try {
            return Loader.loadPDF(bytes);
        } catch (InvalidPasswordException e) {
            throw new UnscannableFileException(
                    "This PDF is password-protected. Remove the password and upload it again.");
        } catch (IOException e) {
            log.info("Rejected an upload PDFBox could not parse: {}", e.getMessage());
            if (UnpackLimit.wasReached()) {
                throw new UnscannableFileException(
                        "This PDF could not be opened: part of it unpacks to an unreasonable size.");
            }
            throw new UnscannableFileException(
                    "This file could not be read as a PDF. It may be damaged or not a PDF at all.");
        }
    }

    /**
     * Cuts one section to its ceiling. A cut is recorded as a limitation rather
     * than only a log line: content past the ceiling is never analysed, so a scan
     * that silently dropped it could report a document as clean on the strength
     * of the part the author chose to show.
     */
    static String bounded(String text, int max, String section, ScanGaps gaps) {
        if (text == null || text.length() <= max) {
            return text;
        }
        log.warn("{} of {} chars exceeds the {} char limit; truncating.", section, text.length(), max);
        gaps.add(String.format("%s was truncated: only the first %,d of %,d characters were analysed.",
                section, max, text.length()));
        return text.substring(0, max) + "\n\n--- TEXT TRUNCATED AT SCAN LIMIT ---";
    }
}
