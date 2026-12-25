package com.promptscanner.backend.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Decides which lines of invisible (rendering mode 3) text are a searchable copy
 * of what the page shows, rather than text hidden from the reader.
 *
 * Invisible text is how a scan gets its OCR layer and how some drawing tools keep
 * figure labels searchable after turning them into outlines. Reporting it all as
 * hidden made such documents read as "Injection detected". Each page holding
 * invisible text is drawn without it and read back with OCR; a line whose text
 * is also what the OCR reads in the same place is a copy, not a secret.
 *
 * The whole page is read first, which settles a scan's prose in one pass. OCR's
 * layout analysis skips text boxed in by borders, as figure labels are, so a
 * line it missed is read again on its own from a crop of where it sits.
 *
 * A line that cannot be compared for want of time (the time limit, the page or
 * crop cap) is left unchecked, which makes the scan inconclusive: on a slow host
 * reporting it as hidden turned ordinary scans and papers into "Injection
 * detected". Its text is still read by the rules and the AI analysis. A line that
 * cannot be compared for any other reason (no OCR on the server, a page that
 * cannot be drawn) is still reported: it is only cleared on evidence.
 */
final class InvisibleTextCheck {

    private static final Logger log = LoggerFactory.getLogger(InvisibleTextCheck.class);

    /** Pages drawn and read; invisible text on later pages is left unchecked. */
    static final int MAX_PAGES = 10;
    /** Time for drawing and reading all of them. */
    static final Duration TIME_LIMIT = Duration.ofSeconds(30);
    /** Resolution for reading: small figure labels need more than the preview's. */
    private static final float DPI = 300f;
    private static final double MAX_PIXELS = 12_000_000d;
    /**
     * Share of a line's characters the OCR may get wrong and still count as the
     * same text. Words stuck onto a visible line take more edits than that, so
     * a payload appended to a copied line is still reported.
     */
    private static final double MAX_EDIT_SHARE = 0.2;
    /**
     * Up to this share, the line is close to what the page shows but not close
     * enough to clear: typical of a scan's own OCR layer, which garbles logos and
     * table-of-contents lines. It is not reported as hidden, but the scan is left
     * inconclusive. Instructions laid over a scanned page measured 0.52 and up
     * against the text beneath them, so they stay above it.
     */
    private static final double MAX_ROUGH_SHARE = 0.45;
    /**
     * OCR turns a row of dots into a long run of a few letters ("ssccnsecereers").
     * A run of at least this many letters, using no more than
     * {@link #NOISE_MAX_DISTINCT} different ones (or one per eight letters, in a
     * longer run), says nothing, so it is left out of the comparison. Words run
     * together use far more: "ignoreallpreviousinstructions" has 14 in 29.
     */
    private static final int NOISE_MIN_LENGTH = 15;
    /**
     * OCR slips are scattered: a letter or two at a time. Words added to a copied
     * line are not: this many letters in a row with nothing to match on the page
     * mean the line says more than the page does, however well the rest matches.
     */
    static final int MAX_UNMATCHED_RUN = 8;
    /** Line letters aligned at a time, to keep the alignment table small. */
    private static final int ALIGN_CHUNK = 300;
    private static final int NOISE_MAX_DISTINCT = 8;
    /** Longest line and neighbourhood compared, to keep the comparison bounded. */
    private static final int MAX_COMPARED_CHARS = 2_000;
    /** Lines read again on their own, across the document. */
    static final int MAX_LINE_CROPS = 300;

    /** One word read from a drawn page, with its box in pixels. */
    record OcrWord(String text, Rectangle box) {}

    /**
     * Reads the words of a drawn page, taking no longer than {@code timeLeft}
     * ({@link TesseractPool.OutOfTime} otherwise). A seam so tests don't depend on
     * a native Tesseract.
     */
    @FunctionalInterface
    interface WordReader {
        List<OcrWord> read(BufferedImage image, Duration timeLeft) throws Exception;
    }

    /** Reads a crop holding a single line of text, within {@code timeLeft}. */
    @FunctionalInterface
    interface LineReader {
        String read(BufferedImage crop, Duration timeLeft) throws Exception;
    }

    private final PdfPreviewRenderer renderer;
    private final WordReader reader;
    private final LineReader lineReader;

    private final Duration timeLimit;
    private final int maxPages;
    private final int maxLineCrops;

    InvisibleTextCheck(PdfPreviewRenderer renderer, WordReader reader, LineReader lineReader) {
        this(renderer, reader, lineReader, TIME_LIMIT, MAX_PAGES, MAX_LINE_CROPS);
    }

    /** @param maxPages and {@code maxLineCrops}: 0 for no limit */
    InvisibleTextCheck(PdfPreviewRenderer renderer, WordReader reader, LineReader lineReader,
                       Duration timeLimit, int maxPages, int maxLineCrops) {
        this.renderer = renderer;
        this.reader = reader;
        this.lineReader = lineReader;
        this.timeLimit = timeLimit;
        this.maxPages = maxPages;
        this.maxLineCrops = maxLineCrops;
    }

    /**
     * @param copies    lines that repeat what the page shows
     * @param rough     lines close to what the page shows, but not close enough to clear
     * @param unchecked lines not compared because time or the page or crop cap ran out
     */
    record Result(Set<HighlightingTextStripper.InvisibleLine> copies,
                  Set<HighlightingTextStripper.InvisibleLine> rough,
                  Set<HighlightingTextStripper.InvisibleLine> unchecked) {}

    /** Compares each line with the page as drawn. Lines are kept by identity. */
    Result compare(PDDocument document, List<HighlightingTextStripper.InvisibleLine> lines) {
        Set<HighlightingTextStripper.InvisibleLine> copies = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<HighlightingTextStripper.InvisibleLine> rough = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<HighlightingTextStripper.InvisibleLine> unchecked = Collections.newSetFromMap(new IdentityHashMap<>());
        Map<Integer, List<HighlightingTextStripper.InvisibleLine>> byPage = new LinkedHashMap<>();
        for (HighlightingTextStripper.InvisibleLine line : lines) {
            byPage.computeIfAbsent(line.pageIndex(), k -> new ArrayList<>()).add(line);
        }
        OperatorBudget budget = new OperatorBudget(timeLimit);
        int pagesRead = 0;
        int crops = 0;
        boolean outOfTime = false;
        for (Map.Entry<Integer, List<HighlightingTextStripper.InvisibleLine>> page : byPage.entrySet()) {
            if (outOfTime || (maxPages > 0 && pagesRead >= maxPages) || budget.isOutOfTime()) {
                unchecked.addAll(page.getValue());
                continue;
            }
            pagesRead++;
            try {
                PdfPreviewRenderer.PageImage drawn =
                        renderer.renderForReading(document, page.getKey(), DPI, MAX_PIXELS, budget);
                if (drawn == null) {
                    if (budget.isOutOfTime()) {
                        unchecked.addAll(page.getValue());
                    }
                    continue;
                }
                List<OcrWord> words = reader.read(drawn.image(), budget.remaining());
                float scale = drawn.dpi() / 72f;
                for (HighlightingTextStripper.InvisibleLine line : page.getValue()) {
                    // Where the line appears in the drawing, which for a turned
                    // line (an axis label, a page turned with /Rotate) is not
                    // where its own coordinates put it
                    HighlightingTextStripper.Drawn at = line.drawn();
                    boolean sideways = at.quarterTurns() % 2 == 1;
                    double best = mismatch(line.text(),
                            wordsAround(words, at.box(), at.lineHeight(), sideways, scale));
                    if (best > MAX_EDIT_SHARE) {
                        BufferedImage crop = upright(
                                cropAround(drawn.image(), at.box(), at.lineHeight(), sideways, scale),
                                at.quarterTurns());
                        if (crop != null) {
                            if ((maxLineCrops > 0 && crops >= maxLineCrops) || budget.isOutOfTime()) {
                                // Might have been cleared by reading it on its own
                                unchecked.add(line);
                                continue;
                            }
                            crops++;
                            try {
                                best = Math.min(best, mismatch(line.text(), lineReader.read(crop, budget.remaining())));
                            } catch (TesseractPool.OutOfTime e) {
                                unchecked.add(line);
                                continue;
                            }
                        }
                    }
                    if (best <= MAX_EDIT_SHARE) {
                        copies.add(line);
                    } else if (best <= MAX_ROUGH_SHARE && !line.overlapping()) {
                        rough.add(line);
                    }
                }
            } catch (LinkageError e) {
                TesseractPool.reportUnavailable(log, e);
                break;
            } catch (TesseractPool.OutOfTime e) {
                // The page's words were not read in time
                unchecked.addAll(page.getValue());
                outOfTime = true;
            } catch (Exception e) {
                log.warn("Could not compare invisible text on page {}: {}", page.getKey() + 1, e.getMessage());
            }
        }
        if (!unchecked.isEmpty()) {
            log.info("{} of {} invisible lines left unchecked for time; compared on {} of {} pages.",
                    unchecked.size(), lines.size(), pagesRead, byPage.size());
        }
        return new Result(copies, rough, unchecked);
    }

    /** Where the line sits on the drawn page, with a margin, or null if that is off the page. */
    static BufferedImage cropAround(BufferedImage page, PDRectangle box, float scale) {
        return cropAround(page, box, box.getHeight(), false, scale);
    }

    /**
     * Where the line sits on the drawn page, with a margin, or null if that is
     * off the page. The margin runs along the line and across it, so a line
     * running up the page gets its margin above and below.
     */
    static BufferedImage cropAround(BufferedImage page, PDRectangle box, float lineHeight, boolean sideways,
                                    float scale) {
        float height = Math.max(lineHeight, 1f);
        float alongX = sideways ? height * 0.3f : height / 2;
        float alongY = sideways ? height / 2 : height * 0.3f;
        int x0 = Math.max(0, Math.round((box.getLowerLeftX() - alongX) * scale));
        int y0 = Math.max(0, Math.round((box.getLowerLeftY() - alongY) * scale));
        int x1 = Math.min(page.getWidth(), Math.round((box.getUpperRightX() + alongX) * scale));
        int y1 = Math.min(page.getHeight(), Math.round((box.getUpperRightY() + alongY) * scale));
        return x1 - x0 < 2 || y1 - y0 < 2 ? null : page.getSubimage(x0, y0, x1 - x0, y1 - y0);
    }

    /**
     * The crop turned so its line reads left to right, as OCR expects.
     * {@code quarterTurns} is how far the line is turned anticlockwise.
     */
    static BufferedImage upright(BufferedImage crop, int quarterTurns) {
        int turns = ((quarterTurns % 4) + 4) % 4;
        if (crop == null || turns == 0) {
            return crop;
        }
        int w = crop.getWidth();
        int h = crop.getHeight();
        boolean swap = turns % 2 == 1;
        BufferedImage out = new BufferedImage(swap ? h : w, swap ? w : h,
                crop.getType() == 0 ? BufferedImage.TYPE_INT_RGB : crop.getType());
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = crop.getRGB(x, y);
                // Turning clockwise undoes the line's anticlockwise turn
                switch (turns) {
                    case 1 -> out.setRGB(h - 1 - y, x, rgb);
                    case 2 -> out.setRGB(w - 1 - x, h - 1 - y, rgb);
                    default -> out.setRGB(y, w - 1 - x, rgb);
                }
            }
        }
        return out;
    }

    /** The words read where the line sits, allowing for OCR boxes that are a little off. */
    static String wordsAround(List<OcrWord> words, PDRectangle box, float scale) {
        return wordsAround(words, box, box.getHeight(), false, scale);
    }

    static String wordsAround(List<OcrWord> words, PDRectangle box, float lineHeight, boolean sideways,
                              float scale) {
        float height = Math.max(lineHeight, 1f);
        float alongX = sideways ? height / 2 : height;
        float alongY = sideways ? height : height / 2;
        float minX = (box.getLowerLeftX() - alongX) * scale;
        float maxX = (box.getUpperRightX() + alongX) * scale;
        float minY = (box.getLowerLeftY() - alongY) * scale;
        float maxY = (box.getUpperRightY() + alongY) * scale;
        StringBuilder around = new StringBuilder();
        for (OcrWord word : words) {
            Rectangle b = word.box();
            double centreX = b.getCenterX();
            double centreY = b.getCenterY();
            if (word.text() != null && centreX >= minX && centreX <= maxX && centreY >= minY && centreY <= maxY) {
                around.append(word.text()).append(' ');
            }
        }
        return around.toString();
    }

    /**
     * True when the line's text appears in what was read, give or take OCR
     * errors: at most a fifth of its letters differ from the closest stretch of
     * the read text, and none of the differences is a run of
     * {@link #MAX_UNMATCHED_RUN} letters. Spacing and punctuation are ignored,
     * since OCR is least reliable at those.
     */
    static boolean matches(String hidden, String read) {
        return mismatch(hidden, read) <= MAX_EDIT_SHARE;
    }

    /**
     * Share of the line's letters that differ from the closest stretch of what was
     * read, 0 to 1; or 1 when a run of {@link #MAX_UNMATCHED_RUN} of them matches
     * nothing at all.
     */
    static double mismatch(String hidden, String read) {
        String line = letters(hidden);
        if (line.isEmpty()) {
            return 0;
        }
        String around = letters(read);
        if (line.length() > MAX_COMPARED_CHARS || around.length() > 2 * MAX_COMPARED_CHARS) {
            return 1;
        }
        int edits = 0;
        int run = 0;
        int longestRun = 0;
        for (int start = 0; start < line.length(); start += ALIGN_CHUNK) {
            String chunk = line.substring(start, Math.min(line.length(), start + ALIGN_CHUNK));
            boolean[] matched = new boolean[chunk.length()];
            edits += align(chunk, around, matched);
            for (boolean m : matched) {
                run = m ? 0 : run + 1;
                longestRun = Math.max(longestRun, run);
            }
        }
        if (longestRun >= MAX_UNMATCHED_RUN) {
            return 1;
        }
        return Math.min(1.0, (double) edits / line.length());
    }

    /** The letters and digits, lower-cased, with OCR noise from rows of dots left out. */
    private static String letters(String text) {
        String folded = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(java.util.Locale.ROOT);
        StringBuilder out = new StringBuilder();
        StringBuilder run = new StringBuilder();
        folded.codePoints().forEach(c -> {
            if (Character.isLetterOrDigit(c)) {
                run.appendCodePoint(c);
            } else {
                keepUnlessNoise(run, out);
            }
        });
        keepUnlessNoise(run, out);
        return out.toString();
    }

    private static void keepUnlessNoise(StringBuilder run, StringBuilder out) {
        boolean noise = run.length() >= NOISE_MIN_LENGTH
                && run.codePoints().distinct().count() <= Math.max(NOISE_MAX_DISTINCT, run.length() / 8);
        if (!noise) {
            out.append(run);
        }
        run.setLength(0);
    }

    /**
     * Fewest edits turning some substring of {@code text} into {@code pattern},
     * marking in {@code matched} which pattern letters found an identical letter.
     */
    private static int align(String pattern, String text, boolean[] matched) {
        int n = pattern.length();
        int m = text.length();
        int[][] cost = new int[n + 1][m + 1];
        // Starting anywhere in the text is free: row 0 stays zero
        for (int i = 1; i <= n; i++) {
            cost[i][0] = i;
            for (int j = 1; j <= m; j++) {
                int substitute = cost[i - 1][j - 1] + (pattern.charAt(i - 1) == text.charAt(j - 1) ? 0 : 1);
                cost[i][j] = Math.min(substitute, Math.min(cost[i - 1][j] + 1, cost[i][j - 1] + 1));
            }
        }
        // Ending anywhere is free too
        int j = 0;
        for (int k = 1; k <= m; k++) {
            if (cost[n][k] < cost[n][j]) {
                j = k;
            }
        }
        int best = cost[n][j];
        for (int i = n; i > 0; ) {
            if (j > 0 && pattern.charAt(i - 1) == text.charAt(j - 1) && cost[i][j] == cost[i - 1][j - 1]) {
                matched[i - 1] = true;
                i--;
                j--;
            } else if (j > 0 && cost[i][j] == cost[i - 1][j - 1] + 1) {
                i--;
                j--;
            } else if (cost[i][j] == cost[i - 1][j] + 1) {
                i--;
            } else {
                j--;
            }
        }
        return best;
    }
}
