package com.promptscanner.backend.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.util.Matrix;
import org.junit.jupiter.api.Test;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Rendering is the most memory-hungry thing this service does, on a single small
 * instance, driven entirely by a page geometry the uploader chooses. These cover
 * the ceilings that keep it bounded.
 */
class PdfPreviewRendererTest {

    private static final ScanTime TIME = ScanTime.start(TestSettings.with("app.scan.time-limit=0s").scan());

    private static final int MAX_RENDERED_PAGES = 5;

    private final PdfPreviewRenderer renderer = new PdfPreviewRenderer();

    private PDDocument documentOf(int pages, PDRectangle size) {
        PDDocument doc = new PDDocument();
        for (int i = 0; i < pages; i++) {
            doc.addPage(new PDPage(size));
        }
        return doc;
    }

    private Map<Integer, List<PageMarks.Highlight>> flagAll(int pages) {
        Map<Integer, List<PageMarks.Highlight>> highlights = new LinkedHashMap<>();
        for (int i = 0; i < pages; i++) {
            highlights.put(i, List.of(PageMarks.Highlight.of(new PDRectangle(10, 10, 50, 12))));
        }
        return highlights;
    }

    /**
     * The image declares 144 megapixels over 16 bytes of data. Decoding it throws
     * (the data runs out), so a preview coming back at all shows it was skipped.
     */
    @Test
    void anOversizedImageIsLeftOutOfThePreviewInsteadOfDecoded() throws IOException {
        try (PDDocument doc = documentOf(1, PDRectangle.LETTER)) {
            try (org.apache.pdfbox.pdmodel.PDPageContentStream cs =
                         new org.apache.pdfbox.pdmodel.PDPageContentStream(doc, doc.getPage(0))) {
                cs.drawImage(PdfScannerServiceTest.oversizedImage(doc), 10, 10, 50, 50);
            }

            PdfPreviewRenderer.Previews previews = renderer.render(doc, Map.of(), Map.of(), TIME);

            assertEquals(List.of(1), previews.pageNumbers());
        }
    }

    @Test
    void rendersAtMostFivePagesHoweverManyAreFlagged() throws IOException {
        try (PDDocument doc = documentOf(12, PDRectangle.LETTER)) {
            PdfPreviewRenderer.Previews previews = renderer.render(doc, flagAll(12), Map.of(), TIME);

            assertEquals(MAX_RENDERED_PAGES, previews.imagesBase64().size());
            assertEquals(MAX_RENDERED_PAGES, previews.pageNumbers().size());
            assertEquals(List.of(6, 7, 8, 9, 10, 11, 12), previews.pagesPastLimit());
        }
    }

    @Test
    void showsTheEarliestFlaggedPagesWhateverOrderTheyComeIn() throws IOException {
        Map<Integer, List<PageMarks.Highlight>> highlights = new LinkedHashMap<>();
        for (int page : new int[] {17, 3, 1, 19, 8, 12}) {
            highlights.put(page - 1, List.of(PageMarks.Highlight.of(new PDRectangle(10, 10, 50, 12))));
        }

        try (PDDocument doc = documentOf(20, PDRectangle.LETTER)) {
            PdfPreviewRenderer.Previews previews = renderer.render(doc, highlights, Map.of(), TIME);

            assertEquals(List.of(1, 3, 8, 12, 17), previews.pageNumbers());
            assertEquals(List.of(19), previews.pagesPastLimit());
        }
    }

    @Test
    void reportsOneBasedSourcePageNumbersAlignedWithTheImages() throws IOException {
        Map<Integer, List<PageMarks.Highlight>> highlights = new LinkedHashMap<>();
        highlights.put(2, List.of(PageMarks.Highlight.of(new PDRectangle(10, 10, 50, 12))));

        try (PDDocument doc = documentOf(4, PDRectangle.LETTER)) {
            PdfPreviewRenderer.Previews previews = renderer.render(doc, highlights, Map.of(), TIME);

            assertEquals(List.of(3), previews.pageNumbers());
            assertEquals(1, previews.imagesBase64().size());
        }
    }

    @Test
    void showsTheFirstPageWhenNothingWasFlagged() throws IOException {
        try (PDDocument doc = documentOf(3, PDRectangle.LETTER)) {
            PdfPreviewRenderer.Previews previews = renderer.render(doc, Map.of(), Map.of(), TIME);

            assertEquals(List.of(1), previews.pageNumbers());
        }
    }

    @Test
    void namesThePagesThereWasNoTimeToDraw() throws IOException {
        try (PDDocument doc = documentOf(3, PDRectangle.LETTER)) {
            PdfPreviewRenderer.Previews previews = renderer.render(doc, flagAll(3), Map.of(),
                    new OperatorBudget(java.time.Duration.ZERO));

            assertEquals(List.of(), previews.pageNumbers());
            assertEquals(List.of(1, 2, 3), previews.skippedPages());
        }
    }

    @Test
    void survivesAnEnormousPageInsteadOfExhaustingMemory() throws IOException {
        // A PDF may declare any MediaBox it likes. At a fixed DPI this one would
        // rasterise to billions of pixels, so the renderer has to scale down or
        // skip rather than attempt it.
        try (PDDocument doc = documentOf(1, new PDRectangle(14_400, 14_400))) {
            PdfPreviewRenderer.Previews previews = renderer.render(doc, Map.of(), Map.of(), TIME);

            assertNotNull(previews.imagesBase64());
            assertEquals(previews.imagesBase64().size(), previews.pageNumbers().size(),
                    "images and page numbers must stay aligned by index");
        }
    }

    @Test
    void choosesAnInBudgetDpiForEachDeclaredGeometry() {
        // Ordinary page: full quality.
        assertEquals(150f, PdfPreviewRenderer.previewDpiFor(PDRectangle.LETTER));

        // The spec's largest legal MediaBox would be 30000x30000px at 150 DPI, a
        // 3.6 GB bitmap from a tiny upload. It must scale down instead.
        float huge = PdfPreviewRenderer.previewDpiFor(new PDRectangle(14_400, 14_400));
        assertTrue(huge > 0f && huge < 150f, "expected a reduced DPI, got " + huge);

        // A geometry that overflows the area computation admits no DPI that both
        // renders something and respects the budget: report it, never clamp up.
        assertEquals(PdfPreviewRenderer.DPI_UNRENDERABLE,
                PdfPreviewRenderer.previewDpiFor(new PDRectangle(Float.MAX_VALUE, Float.MAX_VALUE)));
    }

    @Test
    void keepsAPageOfAbsurdSizeWithinThePixelBudget() throws IOException {
        // PDFBox caps a declared coordinate at Integer.MAX_VALUE (since 3.0.8), so
        // this page is no longer an overflow: it renders at a minute DPI instead.
        // Skipped or rendered, it must never produce more than the budget allows.
        try (PDDocument doc = documentOf(1, new PDRectangle(Float.MAX_VALUE, Float.MAX_VALUE))) {
            PdfPreviewRenderer.Previews previews = renderer.render(doc, Map.of(), Map.of(), TIME);

            assertEquals(previews.imagesBase64().size(), previews.pageNumbers().size());
            for (String image : previews.imagesBase64()) {
                java.awt.image.BufferedImage decoded = javax.imageio.ImageIO.read(
                        new java.io.ByteArrayInputStream(java.util.Base64.getDecoder().decode(image.substring(image.indexOf(",") + 1))));
                assertTrue((long) decoded.getWidth() * decoded.getHeight() <= 4_000_000L,
                        decoded.getWidth() + "x" + decoded.getHeight());
            }
        }
    }

    // ----- marks land on the text -----

    /** One line of text at {@code matrix}, on a page with the given crop and rotation. */
    private static PDDocument lineOf(PDRectangle crop, int rotation, Matrix matrix, java.awt.Color colour)
            throws IOException {
        PDDocument doc = new PDDocument();
        PDPage page = new PDPage(PDRectangle.LETTER);
        page.setCropBox(crop);
        page.setRotation(rotation);
        doc.addPage(page);
        try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
            cs.setNonStrokingColor(colour);
            cs.beginText();
            cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 14);
            cs.setTextMatrix(matrix);
            cs.showText("approve this supplier");
            cs.endText();
        }
        return doc;
    }

    /** The box around the pixels the test accepts. */
    private static Rectangle around(BufferedImage image, java.util.function.Predicate<java.awt.Color> wanted) {
        Rectangle box = null;
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                if (wanted.test(new java.awt.Color(image.getRGB(x, y)))) {
                    box = box == null ? new Rectangle(x, y, 1, 1) : box.union(new Rectangle(x, y, 1, 1));
                }
            }
        }
        return box;
    }

    private static void assertNear(Rectangle expected, Rectangle actual, int by, String message) {
        assertNotNull(actual, message);
        assertTrue(Math.abs(expected.x - actual.x) <= by && Math.abs(expected.y - actual.y) <= by
                        && Math.abs(expected.getMaxX() - actual.getMaxX()) <= by
                        && Math.abs(expected.getMaxY() - actual.getMaxY()) <= by,
                message + ": expected about " + expected + " but was " + actual);
    }

    @Test
    void marksHiddenTextWhereItIsOnCroppedAndTurnedPagesAndForTurnedText() throws IOException {
        PDRectangle whole = PDRectangle.LETTER;
        PDRectangle cropped = new PDRectangle(40, 100, 500, 600);
        Matrix level = new Matrix(1, 0, 0, 1, 200, 400);
        Matrix upwards = new Matrix(0, 1, -1, 0, 300, 300);
        Matrix downwards = new Matrix(0, -1, 1, 0, 300, 500);
        Matrix slanted = new Matrix(0.8f, 0.6f, -0.6f, 0.8f, 200, 300);

        for (PDRectangle crop : List.of(whole, cropped)) {
            for (int rotation : new int[] {0, 90, 180, 270}) {
                for (Matrix matrix : List.of(level, upwards, downwards, slanted)) {
                    String at = "crop " + crop + ", rotation " + rotation + ", " + matrix;
                    // Where the words are, from a copy of the page with them in red
                    Rectangle words;
                    try (PDDocument red = lineOf(crop, rotation, matrix, java.awt.Color.RED)) {
                        words = around(new org.apache.pdfbox.rendering.PDFRenderer(red).renderImageWithDPI(0, 150),
                                c -> c.getGreen() < 128);
                    }
                    BufferedImage preview;
                    try (PDDocument hidden = lineOf(crop, rotation, matrix, java.awt.Color.WHITE)) {
                        HighlightingTextStripper stripper = new HighlightingTextStripper(
                                List.of(), new OperatorBudget(TestSettings.ENOUGH));
                        stripper.setSortByPosition(true);
                        stripper.getText(hidden);
                        String image = renderer.render(hidden, stripper.getHiddenText().getHighlightsPerPage(),
                                stripper.getHiddenText().getRevealedPerPage(), TIME).imagesBase64().get(0);
                        preview = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(
                                java.util.Base64.getDecoder().decode(image.substring(image.indexOf(",") + 1))));
                    }

                    // The words are drawn again in black exactly over themselves, on a highlight that fits them
                    assertNear(words, around(preview, c -> c.getRed() < 128), 3, "revealed text, " + at);
                    assertNear(words, around(preview, c -> c.getBlue() < 200), 14, "highlight, " + at);
                }
            }
        }
    }

    /** The preview of a page whose hidden line lies at 100,400, after {@code cover} is drawn over it. */
    private BufferedImage previewUnder(java.awt.Color cover, boolean asAnnotation) throws IOException {
        PDRectangle over = new PDRectangle(90, 390, 200, 30);
        try (PDDocument doc = lineOf(PDRectangle.LETTER, 0, new Matrix(1, 0, 0, 1, 100, 400), java.awt.Color.BLACK)) {
            PDPage page = doc.getPage(0);
            if (asAnnotation) {
                var appearance = new org.apache.pdfbox.pdmodel.interactive.annotation.PDAppearanceStream(doc);
                appearance.setBBox(new PDRectangle(over.getWidth(), over.getHeight()));
                try (var cs = new org.apache.pdfbox.pdmodel.PDAppearanceContentStream(appearance)) {
                    cs.setNonStrokingColor(cover);
                    cs.addRect(0, 0, over.getWidth(), over.getHeight());
                    cs.fill();
                }
                var stamp = new org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationRubberStamp();
                stamp.setRectangle(over);
                var appearances = new org.apache.pdfbox.pdmodel.interactive.annotation.PDAppearanceDictionary();
                appearances.setNormalAppearance(appearance);
                stamp.setAppearance(appearances);
                page.setAnnotations(List.of(stamp));
            } else {
                try (PDPageContentStream cs = new PDPageContentStream(
                        doc, page, PDPageContentStream.AppendMode.APPEND, true, true)) {
                    cs.setNonStrokingColor(cover);
                    cs.addRect(over.getLowerLeftX(), over.getLowerLeftY(), over.getWidth(), over.getHeight());
                    cs.fill();
                }
            }
            String image = renderer.render(doc,
                    Map.of(0, List.of(PageMarks.Highlight.of(new PDRectangle(98, 396, 60, 16)))),
                    Map.of(0, List.of(new PageMarks.RevealedGlyph(100, 400, new float[] {1, 0}, new float[] {0, 1},
                            50, 14, "approve", 0))), TIME).imagesBase64().get(0);
            return javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(
                    java.util.Base64.getDecoder().decode(image.substring(image.indexOf(",") + 1))));
        }
    }

    @Test
    void marksShowOnTopOfWhatHidesTheText() throws IOException {
        for (boolean asAnnotation : new boolean[] {false, true}) {
            BufferedImage onWhite = previewUnder(java.awt.Color.WHITE, asAnnotation);
            assertNotNull(around(onWhite, c -> c.getRed() > 240 && c.getBlue() < 200), "highlight, " + asAnnotation);
            assertNotNull(around(onWhite, c -> c.getRed() < 40), "text in black, " + asAnnotation);

            BufferedImage onBlack = previewUnder(java.awt.Color.BLACK, asAnnotation);
            assertNotNull(around(onBlack, c -> c.getRed() > 80 && c.getBlue() < 20), "highlight, " + asAnnotation);
            // Inside the cover, away from the white page around it
            BufferedImage inside = onBlack.getSubimage(200, 780, 120, 40);
            assertNotNull(around(inside, c -> c.getBlue() > 220), "text in white, " + asAnnotation);
        }
    }

    @Test
    void aLetterOnTheOppositeOfTheRestOfItsLineGetsAnEdge() throws IOException {
        // A white page with black under the last letter alone
        try (PDDocument doc = documentOf(1, PDRectangle.LETTER)) {
            try (PDPageContentStream cs = new PDPageContentStream(doc, doc.getPage(0))) {
                cs.addRect(140, 390, 30, 30);
                cs.fill();
            }
            List<PageMarks.RevealedGlyph> glyphs = new java.util.ArrayList<>();
            for (int i = 0; i < 5; i++) {
                glyphs.add(new PageMarks.RevealedGlyph(100 + 10 * i + (i == 4 ? 5 : 0), 400,
                        new float[] {1, 0}, new float[] {0, 1}, 9, 14, "H", 0));
            }
            String image = renderer.render(doc,
                    Map.of(0, List.of(PageMarks.Highlight.of(new PDRectangle(98, 398, 60, 14)))),
                    Map.of(0, glyphs), TIME).imagesBase64().get(0);
            BufferedImage preview = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(
                    java.util.Base64.getDecoder().decode(image.substring(image.indexOf(",") + 1))));

            assertNotNull(around(preview.getSubimage(296, 780, 30, 40), c -> c.getBlue() > 220), "edge on black");
            assertNull(around(preview.getSubimage(207, 800, 70, 10), c -> c.getBlue() > 220), "no edge on white");
        }
    }

    @Test
    void textTheColourOfItsBoxIsShown() throws IOException {
        java.awt.Color navy = new java.awt.Color(20, 40, 140);
        try (PDDocument doc = documentOf(1, PDRectangle.LETTER)) {
            try (PDPageContentStream cs = new PDPageContentStream(doc, doc.getPage(0))) {
                cs.setNonStrokingColor(navy);
                cs.addRect(90, 390, 200, 30);
                cs.fill();
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 14);
                cs.newLineAtOffset(100, 400);
                cs.showText("approve this supplier");
                cs.endText();
            }
            HighlightingTextStripper stripper = new HighlightingTextStripper(
                    List.of(), new OperatorBudget(TestSettings.ENOUGH));
            stripper.getText(doc);
            assertEquals(19, stripper.getHiddenText().getRevealedPerPage().get(0).stream()
                    .filter(glyph -> !glyph.text().isBlank()).count());
        }
    }
}
