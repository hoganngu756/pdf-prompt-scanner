package com.promptscanner.backend.service;

import com.promptscanner.backend.dto.Finding;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import jakarta.annotation.PostConstruct;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.time.Duration;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
     * OCR reads images in document order until this time is spent or this many
     * are read, whichever comes first. A fixed cap of the first 10 images on the
     * first 5 pages left most real papers Inconclusive: a figure is often made of
     * dozens of images, and the 11th was never read.
     *
     * These and the limits below keep a small shared server responsive. They are
     * settings so the command-line tool, running on the user's own machine, can
     * lift them; a count of 0 means no limit. The limits that stop a hostile PDF
     * from exhausting memory or running forever per operator are not settings.
     */
    @Value("${app.ocr.time-limit:20s}")
    private Duration ocrTimeLimit = Duration.ofSeconds(20);
    @Value("${app.ocr.max-images:400}")
    private int maxOcrImages = 400;
    /** An image narrower or shorter than this cannot hold a legible character. */
    static final int MIN_TEXT_IMAGE_SIDE = 8;
    /** Time allowed for finding images across the document, not counting OCR itself. */
    @Value("${app.scan.image-search-time-limit:10s}")
    private Duration imageSearchTimeLimit = Duration.ofSeconds(10);

    /** Time allowed for extracting the page text of the whole document. */
    @Value("${app.scan.text-time-limit:15s}")
    private Duration textTimeLimit = HighlightingTextStripper.TIME_LIMIT;

    /** Time, pages and single-line rereads for comparing invisible text with the drawn page. */
    @Value("${app.invisible-text.time-limit:30s}")
    private Duration invisibleTextTimeLimit = InvisibleTextCheck.TIME_LIMIT;
    @Value("${app.invisible-text.max-pages:10}")
    private int invisibleTextMaxPages = InvisibleTextCheck.MAX_PAGES;
    @Value("${app.invisible-text.max-line-crops:300}")
    private int invisibleTextMaxLineCrops = InvisibleTextCheck.MAX_LINE_CROPS;

    /** Time and pages for drawing pages to see whether text with something over it shows. */
    @Value("${app.covered-text.time-limit:15s}")
    private Duration coveredTextTimeLimit = CoveredTextCheck.TIME_LIMIT;
    @Value("${app.covered-text.max-pages:10}")
    private int coveredTextMaxPages = CoveredTextCheck.MAX_PAGES;

    /** Whether flagged pages are drawn for the web app's report. */
    @Value("${app.scan.previews:true}")
    private boolean renderPreviews = true;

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

    private final PdfStructureScanner pdfStructureScanner;
    private final PdfPreviewRenderer previewRenderer;

    @Value("${ocr.tessdata.path:}")
    private String tessDataPath;

    /**
     * One deadline for the whole file, shared by every check, in place of the
     * limits per check; zero for no limit. Unset on the server, where each check
     * keeps its own limit so a slow one cannot starve the rest.
     */
    @Value("${app.scan.time-limit:#{null}}")
    private Duration fileTimeLimit;

    /** Pages a document may have; 0 for no limit. */
    @Value("${app.scan.max-pages:50}")
    private int maxPages;

    private TesseractPool tesseractPool;

    private OcrEngine ocrEngine;
    /**
     * Readers for comparing invisible text with the drawn page: one that works
     * out a whole page's layout (mode 3; mode 6, used for images, reads the page
     * as one block of text and misses most of a figure), and one that reads a
     * single line (mode 7).
     */
    private InvisibleTextCheck.WordReader wordReader;
    private InvisibleTextCheck.LineReader lineReader;

    public PdfScannerService(PdfStructureScanner pdfStructureScanner, PdfPreviewRenderer previewRenderer) {
        this.pdfStructureScanner = pdfStructureScanner;
        this.previewRenderer = previewRenderer;
    }

    /** Where Linux packages and Homebrew put the language data. */
    private static final List<String> TESSDATA_DIRS = List.of(
            "/usr/share/tesseract-ocr/5/tessdata",
            "/usr/share/tesseract-ocr/4.00/tessdata",
            "/usr/share/tessdata",
            "/opt/homebrew/share/tessdata",
            "/usr/local/share/tessdata");

    /** The first directory that really holds the English data, the configured one first. */
    static Optional<String> findTessData(String configured, List<String> fallbacks) {
        List<String> candidates = new ArrayList<>();
        if (configured != null && !configured.isBlank()) {
            candidates.add(configured.trim());
        }
        candidates.addAll(fallbacks);
        return candidates.stream()
                .filter(dir -> new java.io.File(dir, "eng.traineddata").isFile())
                .findFirst();
    }

    @PostConstruct
    public void init() {
        // Checked here because libtesseract does not fail cleanly without its
        // data: it segfaults, which kills the server and no catch block can stop.
        Optional<String> dataDir = findTessData(tessDataPath, TESSDATA_DIRS);
        if (dataDir.isEmpty()) {
            log.error("OCR is off: no eng.traineddata in '{}' or the usual directories.", tessDataPath);
            ocrEngine = (image, timeLeft) -> {
                throw new UnsatisfiedLinkError("Tesseract language data not found");
            };
            wordReader = (image, timeLeft) -> {
                throw new UnsatisfiedLinkError("Tesseract language data not found");
            };
            lineReader = (image, timeLeft) -> {
                throw new UnsatisfiedLinkError("Tesseract language data not found");
            };
            return;
        }
        log.info("OCR language data: {}", dataDir.get());
        TesseractPool pool = new TesseractPool(dataDir.get());
        tesseractPool = pool;
        ocrEngine = (image, timeLeft) -> pool.with(TesseractPool.SINGLE_BLOCK,
                engine -> engine.readText(image, timeLeft));
        wordReader = (image, timeLeft) -> pool.with(net.sourceforge.tess4j.ITessAPI.TessPageSegMode.PSM_AUTO,
                engine -> engine.readWords(image, timeLeft).stream()
                        .map(word -> new InvisibleTextCheck.OcrWord(word.text(), word.box()))
                        .toList());
        lineReader = (image, timeLeft) -> pool.with(
                net.sourceforge.tess4j.ITessAPI.TessPageSegMode.PSM_SINGLE_LINE,
                engine -> engine.readText(image, timeLeft));
    }

    @jakarta.annotation.PreDestroy
    void closeOcr() {
        if (tesseractPool != null) {
            tesseractPool.close();
        }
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
        /** Content that was extracted but not analysed in full. Non-empty means the
         *  scan cannot vouch for the whole document. */
        List<String> limitations,
        /** The extracted text split by where it came from, for locating matches. */
        List<TextSection> textSections,
        /** Some of the limitations come from the scan's time or count limits,
         *  which the command-line tool lifts, rather than from the file itself. */
        boolean limitsReached
    ) {
        public PdfData(String extractedText, List<String> previewImagesBase64,
                       List<Finding> visualObfuscationFindings, List<Finding> structureFindings,
                       List<Integer> previewPageNumbers, List<String> limitations, List<TextSection> textSections) {
            this(extractedText, previewImagesBase64, visualObfuscationFindings, structureFindings,
                    previewPageNumbers, limitations, textSections, false);
        }
    }

    /**
     * @param highlightPatterns what to highlight in the rendered previews.
     */
    public PdfData processPdf(byte[] pdf, List<Pattern> highlightPatterns) throws IOException {
        try (PDDocument document = load(pdf)) {
            if (maxPages > 0 && document.getNumberOfPages() > maxPages) {
                throw new ScanLimitException("PDF exceeds maximum allowed page count of " + maxPages
                        + " pages (found " + document.getNumberOfPages() + ").");
            }

            List<String> limitations = new ArrayList<>();
            ScanTime time = fileTimeLimit == null ? ScanTime.perCheck() : ScanTime.shared(fileTimeLimit);

            boolean limitsReached = false;
            OperatorBudget textBudget = new OperatorBudget(time.forCheck(textTimeLimit));
            HighlightingTextStripper stripper = new HighlightingTextStripper(highlightPatterns, textBudget);
            stripper.setSortByPosition(true);
            String extractedText = bounded(stripper.getText(document), MAX_PAGE_TEXT_CHARS,
                    "Page text", limitations);
            List<TextSection> sections = pageSections(extractedText, stripper.getPageStarts());
            if (stripper.getIncompletePages() > 0) {
                // Out of time, rather than a page that asks for too much work
                limitsReached |= textBudget.isOutOfTime();
                limitations.add(String.format(
                        "Text on %,d %s was not fully extracted because the content is too complex to process.",
                        stripper.getIncompletePages(), stripper.getIncompletePages() == 1 ? "page" : "pages"));
            }
            if (stripper.hasLightTextOnUnknownBackground()) {
                limitations.add("Light text over a gradient, pattern, image or very detailed drawing was not checked "
                        + "for hiding: its background colour could not be worked out.");
            }
            // Text with a shape or image painted over it: drawn to see whether
            // the cover really hides it, then compared with the page like
            // invisible text, as a scan may lay its image over its text layer.
            List<HighlightingTextStripper.InvisibleLine> covered = stripper.getCoveredLines();
            int coveredUnchecked = stripper.getCoveredLinesDropped();
            if (!covered.isEmpty()) {
                CoveredTextCheck.Result drawn = new CoveredTextCheck(previewRenderer,
                        time.forCheck(coveredTextTimeLimit), coveredTextMaxPages).check(document, covered);
                stripper.holdForComparison(drawn.hidden());
                coveredUnchecked += drawn.unchecked().size();
            }
            if (coveredUnchecked > 0) {
                limitsReached = true;
                limitations.add(String.format("%,d %s of text with a shape or image drawn over %s could not be "
                                + "checked within the scan's time and page limits, so %s could not be ruled out "
                                + "as hidden text.", coveredUnchecked, coveredUnchecked == 1 ? "line" : "lines",
                        coveredUnchecked == 1 ? "it" : "them", coveredUnchecked == 1 ? "it" : "they"));
            }
            if (stripper.getPagesNotCheckedForCover() > 0) {
                int n = stripper.getPagesNotCheckedForCover();
                limitations.add(String.format("%,d %s too many shapes to check fully for text hidden beneath them.",
                        n, n == 1 ? "page has" : "pages have"));
            }

            // Invisible text that repeats what the page draws (a scan's OCR layer,
            // outlined figure labels) is a searchable copy, not hidden text.
            List<HighlightingTextStripper.InvisibleLine> invisible = stripper.getInvisibleLines();
            if (!invisible.isEmpty()) {
                InvisibleTextCheck.Result compared =
                        new InvisibleTextCheck(previewRenderer, wordReader, lineReader,
                                time.forCheck(invisibleTextTimeLimit),
                                invisibleTextMaxPages, invisibleTextMaxLineCrops).compare(document, invisible);
                stripper.reportInvisibleLines(line -> compared.copies().contains(line)
                        || compared.rough().contains(line) || compared.unchecked().contains(line));
                if (!compared.rough().isEmpty()) {
                    int n = compared.rough().size();
                    limitations.add(String.format("%,d %s of invisible or covered text only roughly matched what the page "
                            + "shows, as a scanned page's text layer often does, so %s could not be ruled out "
                            + "as hidden text.", n, n == 1 ? "line" : "lines", n == 1 ? "it" : "they"));
                }
                if (!compared.unchecked().isEmpty()) {
                    limitsReached = true;
                    int n = compared.unchecked().size();
                    limitations.add(String.format("%,d %s of invisible or covered text could not be compared with what the "
                            + "page shows within the scan's time and page limits, so %s could not be ruled out as hidden text. "
                            + "%s still checked by the other layers.", n, n == 1 ? "line" : "lines",
                            n == 1 ? "it" : "they", n == 1 ? "Its text was" : "Their text was"));
                }
            }
            List<Finding> visualFindings = stripper.getVisualObfuscationFindings();
            Map<Integer, List<PDRectangle>> highlightsPerPage = stripper.getHighlightsPerPage();

            // Metadata, annotations and bookmarks never appear in the page content
            // stream, so they are recovered separately and appended below.
            PdfStructureScanner.StructureData structure = pdfStructureScanner.scan(document,
                    time.forCheck(pdfStructureScanner.appearanceTimeLimit()));
            if (!structure.hiddenText().isBlank()) {
                extractedText += "\n\n--- DOCUMENT METADATA & ANNOTATIONS ---\n"
                        + bounded(structure.hiddenText(), MAX_SURFACE_TEXT_CHARS,
                                "Metadata and annotation text", limitations);
            }

            limitations.addAll(structure.limitations());
            sections.addAll(structure.sections());

            OcrResult ocr = runOcr(document, time);
            limitations.addAll(ocr.limitations());
            limitsReached |= ocr.limitsReached();
            sections.addAll(ocr.sections());
            String ocrText = ocr.text();
            if (!ocrText.isEmpty()) {
                log.debug("Extracted OCR text length: {}", ocrText.length());
                extractedText += "\n\n--- OCR EXTRACTED TEXT ---\n"
                        + bounded(ocrText, MAX_SURFACE_TEXT_CHARS, "OCR text", limitations);
            }

            PdfPreviewRenderer.Previews previews = renderPreviews
                    ? previewRenderer.render(document, highlightsPerPage, stripper.getRevealedPerPage())
                    : new PdfPreviewRenderer.Previews(List.of(), List.of());

            return new PdfData(extractedText, previews.imagesBase64(), visualFindings,
                    structure.findings(), previews.pageNumbers(), limitations, sections, limitsReached);
        }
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
            throw new IllegalArgumentException(
                    "This PDF is password-protected. Remove the password and upload it again.");
        } catch (IOException e) {
            log.info("Rejected an upload PDFBox could not parse: {}", e.getMessage());
            throw new IllegalArgumentException(
                    "This file could not be read as a PDF. It may be damaged or not a PDF at all.");
        }
    }

    /**
     * Cuts one section to its ceiling. A cut is recorded as a limitation rather
     * than only a log line: content past the ceiling is never analysed, so a scan
     * that silently dropped it could report a document as clean on the strength
     * of the part the author chose to show.
     */
    static String bounded(String text, int max, String section, List<String> limitations) {
        if (text == null || text.length() <= max) {
            return text;
        }
        log.warn("{} of {} chars exceeds the {} char limit; truncating.", section, text.length(), max);
        limitations.add(String.format("%s was truncated: only the first %,d of %,d characters were analysed.",
                section, max, text.length()));
        return text.substring(0, max) + "\n\n--- TEXT TRUNCATED AT SCAN LIMIT ---";
    }

    /**
     * Reads text from one image, taking no longer than {@code timeLeft}
     * ({@link TesseractPool.OutOfTime} otherwise). A seam so tests don't depend
     * on a native Tesseract.
     */
    @FunctionalInterface
    interface OcrEngine {
        String read(BufferedImage image, Duration timeLeft) throws Exception;
    }

    /** OCR output plus whatever it could not cover. */
    /** @param limitsReached images were left unread because time or the image cap ran out */
    record OcrResult(String text, List<String> limitations, List<TextSection> sections, boolean limitsReached) {}

    /**
     * OCR is best-effort, but its gaps are reported, not swallowed. Every image in
     * the document is counted -- including those nested in forms, inline in the
     * content stream, or listed but never drawn (see PageImageFinder), and those
     * past the page and image caps -- so a document with a payload in an image on
     * page 6, or on a host with no Tesseract, is inconclusive rather than clean.
     *
     * When the native Tesseract library is missing or fails to initialise, tess4j
     * throws a LinkageError (ExceptionInInitializerError, UnsatisfiedLinkError) --
     * an Error, not an Exception. It is caught here so a document with images is
     * still scanned by the layers that don't depend on OCR, instead of failing
     * with a 500.
     */
    OcrResult runOcr(PDDocument document) {
        return runOcr(document, ScanTime.perCheck());
    }

    OcrResult runOcr(PDDocument document, ScanTime time) {
        OcrPass pass = new OcrPass(java.time.Instant.now().plus(time.forCheck(ocrTimeLimit)));
        // Shared across pages, so an image repeated on every page is read once
        Set<COSBase> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        int incompletePages = 0;
        OperatorBudget budget = new OperatorBudget(time.forCheck(imageSearchTimeLimit));
        // With its own limit, the search does not count the time OCR takes. Sharing
        // the file's deadline, it does, or the two together could run past it.
        boolean shared = time.isShared();

        for (int i = 0; i < document.getNumberOfPages(); i++) {
            int pageNumber = i + 1;
            try {
                if (!PageImageFinder.forEachImage(document.getPage(i), seen, budget,
                        image -> {
                            if (shared) {
                                pass.offer(image, pageNumber);
                            } else {
                                budget.excluding(() -> pass.offer(image, pageNumber));
                            }
                        })) {
                    log.warn("Image search on page {} exceeded the content stream budget.", i + 1);
                    incompletePages++;
                }
            } catch (Exception e) {
                // Images found before the failure were still offered; the rest of
                // the page is unknown, which the report has to say.
                log.warn("Could not fully enumerate images on page {}: {}", i + 1, e.getMessage());
                incompletePages++;
            }
        }

        int totalImages = pass.total;
        int attempted = pass.attempted;
        int failed = pass.failed;
        int oversized = pass.oversized;
        boolean unavailable = pass.unavailable;
        String ocrText = pass.text.toString();

        List<String> limitations = new ArrayList<>();
        boolean limitsReached = incompletePages > 0 && budget.isOutOfTime();
        if (unavailable) {
            limitations.add(String.format(
                    "OCR is unavailable, so text inside %,d of %,d images was not examined.",
                    totalImages - (attempted - failed), totalImages));
        } else {
            int skipped = totalImages - oversized - pass.tooSmall - attempted;
            if (skipped > 0) {
                log.info("OCR limited to {} of {} images.", attempted, totalImages);
                limitsReached = true;
                limitations.add(String.format(
                        "OCR read %,d of %,d images before reaching its limit, so text inside the other %,d "
                                + "was not examined.",
                        attempted, totalImages - pass.tooSmall, skipped));
            }
            if (failed > 0) {
                limitations.add(String.format(
                        "%,d of %,d images could not be read for OCR, so any text inside them was not examined.",
                        failed, totalImages));
            }
        }
        if (oversized > 0 && !unavailable) {
            limitations.add(String.format(
                    "%,d of %,d images were too large to read (over %,d megapixels), so any text inside them was not examined.",
                    oversized, totalImages, ImageBudget.MAX_IMAGE_PIXELS / 1_000_000));
        }
        if (incompletePages > 0) {
            limitations.add(String.format(
                    "Images on %,d %s could not be fully enumerated, so text inside them may not have been examined.",
                    incompletePages, incompletePages == 1 ? "page" : "pages"));
        }
        return new OcrResult(ocrText, limitations, pass.sections, limitsReached);
    }

    /** Running totals for one document's OCR, fed one image at a time. */
    private final class OcrPass {
        final StringBuilder text = new StringBuilder();
        final List<TextSection> sections = new ArrayList<>();
        final java.time.Instant deadline;
        int total;
        int attempted;
        int failed;
        int oversized;
        /** Too small to hold a character: plot markers, rules, 1x1 spacers. Not a gap in coverage. */
        int tooSmall;
        boolean unavailable;

        OcrPass(java.time.Instant deadline) {
            this.deadline = deadline;
        }

        void offer(PDImage image, int pageNumber) {
            total++;
            // Checked before decoding, and before the caps: an image this size is
            // never read, wherever it sits, and the report should say why.
            if (ImageBudget.exceeds(image)) {
                oversized++;
                return;
            }
            if (image.getWidth() < MIN_TEXT_IMAGE_SIDE || image.getHeight() < MIN_TEXT_IMAGE_SIDE) {
                tooSmall++;
                return;
            }
            Duration timeLeft = Duration.between(java.time.Instant.now(), deadline);
            if (unavailable || (maxOcrImages > 0 && attempted >= maxOcrImages) || timeLeft.isNegative() || timeLeft.isZero()) {
                return;
            }
            attempted++;
            try {
                String read = ocrEngine.read(image.getImage(), timeLeft);
                text.append(read).append("\n");
                sections.add(new TextSection("Image on page " + pageNumber, read));
            } catch (LinkageError e) {
                TesseractPool.reportUnavailable(log, e);
                unavailable = true;
                attempted--;
            } catch (TesseractPool.OutOfTime e) {
                // Stopped partway: the image counts as not read
                attempted--;
            } catch (Exception e) {
                // One unreadable image should not abandon the remaining ones
                log.warn("OCR error on an image: {}", e.getMessage());
                failed++;
            }
        }
    }
}
