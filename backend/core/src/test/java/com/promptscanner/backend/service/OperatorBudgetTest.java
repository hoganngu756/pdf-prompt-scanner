package com.promptscanner.backend.service;

import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class OperatorBudgetTest {

    private static final Duration AMPLE = Duration.ofMinutes(10);

    /** Small enough that the tests are quick; the bomb asks for about 10^9. */
    private static OperatorBudget smallBudget() {
        return new OperatorBudget(1_000, AMPLE, System::nanoTime);
    }

    @Test
    void chargesUpToThePerPageLimitAndResetsOnTheNextPage() {
        OperatorBudget budget = new OperatorBudget(2, AMPLE, () -> 0L);
        budget.charge();
        budget.charge();
        assertThrows(OperatorBudget.Exceeded.class, budget::charge);

        budget.startPage();
        assertDoesNotThrow(budget::charge);
    }

    @Test
    void timeSpentIsNotRefundedByANewPageButExcludedWorkIsNotCounted() {
        AtomicLong now = new AtomicLong();
        OperatorBudget budget = new OperatorBudget(100, Duration.ofNanos(10), now::get);

        budget.excluding(() -> now.addAndGet(50));
        assertDoesNotThrow(budget::charge);

        now.addAndGet(10);
        budget.startPage();
        assertTrue(budget.isOutOfTime());
        assertThrows(OperatorBudget.Exceeded.class, budget::charge);
    }

    @Test
    void theFilesDeadlineEndsTheBudgetEvenDuringExcludedWork() {
        AtomicLong now = new AtomicLong();
        OperatorBudget budget = new OperatorBudget(AMPLE, () -> now.get() > 0);
        assertDoesNotThrow(budget::charge);

        budget.excluding(() -> now.set(1));
        assertThrows(OperatorBudget.Exceeded.class, budget::charge);
    }

    /** Regression: the clock was read between operators only, and one can show any number of letters. */
    @Test
    void extractionStopsPartwayThroughASingleLongLine() throws IOException {
        try (PDDocument document = new PDDocument()) {
            addTextPage(document, "a".repeat(50_000));

            HighlightingTextStripper stripper = new HighlightingTextStripper(List.of(), outOfTimeAfter(50));
            String text = stripper.getText(document);

            assertTrue(text.contains("aaa"), "what was read is kept");
            assertTrue(text.length() < 45_000, "read " + text.length());
            assertEquals(1, stripper.getIncompletePages());
        }
    }

    @Test
    void drawingStopsPartwayThroughASingleLongLine() throws IOException {
        try (PDDocument document = new PDDocument()) {
            addTextPage(document, "a".repeat(50_000));

            assertTrue(new PdfPreviewRenderer().render(document, Map.of(0, List.of()), Map.of(), outOfTimeAfter(50))
                    .pageNumbers().isEmpty());
        }
    }

    /** Runs out after being asked this many times whether it has. */
    private static OperatorBudget outOfTimeAfter(int looks) {
        AtomicLong asked = new AtomicLong();
        return new OperatorBudget(AMPLE, () -> asked.incrementAndGet() > looks);
    }

    @Test
    @org.junit.jupiter.api.Timeout(30)
    void textExtractionStopsAtTheBombButKeepsTheRestOfTheDocument() throws IOException {
        try (PDDocument document = new PDDocument()) {
            addBombPage(document, "before the bomb");
            addTextPage(document, "on the next page");

            HighlightingTextStripper stripper = new HighlightingTextStripper(List.of(), smallBudget());
            String text = stripper.getText(document);

            assertTrue(text.contains("before the bomb"), text);
            assertTrue(text.contains("on the next page"), text);
            assertEquals(1, stripper.getIncompletePages());
        }
    }

    @Test
    void textExtractionReportsEveryPageLeftWhenTimeRunsOut() throws IOException {
        try (PDDocument document = new PDDocument()) {
            addTextPage(document, "one");
            addTextPage(document, "two");

            HighlightingTextStripper stripper = new HighlightingTextStripper(
                    List.of(), new OperatorBudget(Duration.ZERO));
            stripper.getText(document);

            assertEquals(2, stripper.getIncompletePages());
        }
    }

    /** PDFBox swallows an IOException raised inside a form, so this guards the signal. */
    @Test
    @org.junit.jupiter.api.Timeout(30)
    void imageSearchReportsAPageCutShortInsideAForm() throws IOException {
        try (PDDocument document = new PDDocument()) {
            PDPage page = addBombPage(document, "text");

            boolean complete = PageImageFinder.forEachImage(page, new HashSet<>(), smallBudget(), image -> { });

            assertFalse(complete);
        }
    }

    @Test
    @org.junit.jupiter.api.Timeout(30)
    void previewSkipsThePageThatExceedsTheBudgetAndRendersTheOthers() throws IOException {
        try (PDDocument document = new PDDocument()) {
            addBombPage(document, "bomb");
            addTextPage(document, "fine");

            PdfPreviewRenderer.Previews previews = new PdfPreviewRenderer().render(document,
                    Map.of(0, List.of(), 1, List.of()), Map.of(), smallBudget());

            assertEquals(List.of(2), previews.pageNumbers());
            assertEquals(1, previews.imagesBase64().size());
        }
    }

    private static void addTextPage(PDDocument document, String text) throws IOException {
        PDPage page = new PDPage();
        document.addPage(page);
        PDResources resources = new PDResources();
        page.setResources(resources);
        setContent(document, page, resources, textOperators(text));
    }

    /** A page that shows some text and then draws nine levels of forms, ten apiece. */
    private static PDPage addBombPage(PDDocument document, String text) throws IOException {
        PDFormXObject inner = null;
        for (int level = 0; level < 9; level++) {
            PDFormXObject form = new PDFormXObject(document);
            form.setBBox(new PDRectangle(10, 10));
            PDResources resources = new PDResources();
            form.setResources(resources);
            String content = "";
            if (inner != null) {
                resources.put(COSName.getPDFName("N"), inner);
                content = "/N Do\n".repeat(10);
            }
            try (OutputStream out = form.getContentStream().createOutputStream(COSName.FLATE_DECODE)) {
                out.write(content.getBytes(StandardCharsets.US_ASCII));
            }
            inner = form;
        }
        PDPage page = new PDPage();
        document.addPage(page);
        PDResources resources = new PDResources();
        page.setResources(resources);
        resources.put(COSName.getPDFName("N"), inner);
        setContent(document, page, resources, textOperators(text) + "/N Do\n");
        return page;
    }

    private static String textOperators(String text) {
        return "BT /F1 12 Tf 50 700 Td (" + text + ") Tj ET\n";
    }

    private static void setContent(PDDocument document, PDPage page, PDResources resources, String content)
            throws IOException {
        resources.put(COSName.getPDFName("F1"), new PDType1Font(Standard14Fonts.FontName.HELVETICA));
        PDStream stream = new PDStream(document);
        try (OutputStream out = stream.createOutputStream()) {
            out.write(content.getBytes(StandardCharsets.US_ASCII));
        }
        page.setContents(stream);
    }
}
