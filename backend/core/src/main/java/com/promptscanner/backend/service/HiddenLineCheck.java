package com.promptscanner.backend.service;

import com.promptscanner.backend.config.ScannerSettings;
import org.apache.pdfbox.pdmodel.PDDocument;

import java.io.IOException;
import java.util.List;

/**
 * Settles the lines that only might be hidden: those with something drawn over
 * them, and those in invisible text. What is left unsettled is a gap in the scan.
 */
final class HiddenLineCheck {

    private final PdfPreviewRenderer renderer;
    private final OcrReader reader;
    private final ScannerSettings settings;

    HiddenLineCheck(PdfPreviewRenderer renderer, OcrReader reader, ScannerSettings settings) {
        this.renderer = renderer;
        this.reader = reader;
        this.settings = settings;
    }

    /**
     * Text with something painted over it: drawn to see whether the cover really
     * hides it. What is hidden is then compared with the page like invisible text,
     * as a scan may lay its image over its text layer.
     */
    void checkCovered(PDDocument document, HiddenTextReport hiddenText, ScanTime time, ScanGaps gaps)
            throws IOException {
        List<HiddenTextReport.InvisibleLine> covered = hiddenText.getCoveredLines();
        int unchecked = hiddenText.getCoveredLinesDropped();
        if (!covered.isEmpty()) {
            CoveredTextCheck.Result drawn = new CoveredTextCheck(renderer,
                    time.forCheck(settings.coveredText().timeLimit()), settings.coveredText().maxPages())
                    .check(document, covered);
            hiddenText.holdForComparison(drawn.hidden());
            unchecked += drawn.unchecked().size();
        }
        if (unchecked > 0) {
            gaps.addFromLimit(String.format("%,d %s of text with something drawn over %s could not be "
                            + "checked within the scan's time and page limits, so %s could not be ruled out "
                            + "as hidden text.", unchecked, unchecked == 1 ? "line" : "lines",
                    unchecked == 1 ? "it" : "them", unchecked == 1 ? "it" : "they"));
        }
    }

    /**
     * Invisible text that repeats what the page draws (a scan's OCR layer,
     * outlined figure labels) is a searchable copy, not hidden text.
     */
    void checkInvisible(PDDocument document, HiddenTextReport hiddenText, ScanTime time, ScanGaps gaps)
            throws IOException {
        List<HiddenTextReport.InvisibleLine> invisible = hiddenText.getInvisibleLines();
        if (invisible.isEmpty()) {
            return;
        }
        ScannerSettings.InvisibleText limits = settings.invisibleText();
        InvisibleTextCheck.Result compared = new InvisibleTextCheck(renderer, reader::readWords, reader::readLine,
                time.forCheck(limits.timeLimit()), limits.maxPages(), limits.maxLineCrops())
                .compare(document, invisible);
        hiddenText.reportInvisibleLines(line -> compared.copies().contains(line)
                || compared.rough().contains(line) || compared.unchecked().contains(line));
        if (!compared.rough().isEmpty()) {
            int n = compared.rough().size();
            gaps.add(String.format("%,d %s of invisible or covered text only roughly matched what the page "
                    + "shows, as a scanned page's text layer often does, so %s could not be ruled out "
                    + "as hidden text.", n, n == 1 ? "line" : "lines", n == 1 ? "it" : "they"));
        }
        if (!compared.unchecked().isEmpty()) {
            int n = compared.unchecked().size();
            gaps.addFromLimit(String.format("%,d %s of invisible or covered text could not be compared with what the "
                    + "page shows within the scan's time and page limits, so %s could not be ruled out as hidden text. "
                    + "%s still checked by the other layers.", n, n == 1 ? "line" : "lines",
                    n == 1 ? "it" : "they", n == 1 ? "Its text was" : "Their text was"));
        }
    }
}
