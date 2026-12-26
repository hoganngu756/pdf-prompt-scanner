package com.promptscanner.backend.service;

import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSInteger;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSNull;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** Page lists that say something other than what is in them. */
class PageListTest {

    private static final String BOX = "/MediaBox[0 0 612 792]";
    private static final String FONT = "/Resources<</Font<</H<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>>>>>";

    private final FakeOcr ocr = new FakeOcr();
    private final PdfScannerService service = new PdfScannerService(new PdfStructureScanner(),
            new PdfPreviewRenderer(), ocr, TestSettings.with());

    /** Object 2 is the list; page 3 says "First words" and page 4 "Second words". */
    private static byte[] pdf(String list, String page4, String... more) {
        StringBuilder out = new StringBuilder("%PDF-1.7\n1 0 obj <</Type/Catalog/Pages 2 0 R>> endobj\n");
        out.append("2 0 obj <<").append(list).append(">> endobj\n");
        out.append("3 0 obj <</Type/Page/Parent 2 0 R/Contents 5 0 R").append(BOX).append(FONT).append(">> endobj\n");
        out.append("4 0 obj <<").append(page4).append("/Contents 6 0 R>> endobj\n");
        out.append("5 0 obj ").append(words("First words")).append(" endobj\n");
        out.append("6 0 obj ").append(words("Second words")).append(" endobj\n");
        for (int i = 0; i < more.length; i++) {
            out.append(7 + i).append(" 0 obj ").append(more[i]).append(" endobj\n");
        }
        return out.append("trailer <</Root 1 0 R>>\n%%EOF").toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String words(String words) {
        String content = "BT /H 14 Tf 60 700 Td (" + words + ") Tj ET";
        return "<</Length " + content.length() + ">>\nstream\n" + content + "\nendstream";
    }

    private static String list(int count, String kids) {
        return "/Type/Pages/Count " + count + "/Kids[" + kids + "]";
    }

    static Stream<Arguments> misleading() {
        String page = "/Type/Page/Parent 2 0 R" + BOX + FONT;
        String both = "3 0 R 4 0 R";
        return Stream.of(
                arguments("ordinary", pdf(list(2, both), page)),
                arguments("a page with no label", pdf(list(2, both), "/Parent 2 0 R" + BOX + FONT)),
                arguments("a page with a wrong label", pdf(list(2, both), "/Type/Pagee/Parent 2 0 R" + BOX + FONT)),
                arguments("a page labelled as a list", pdf(list(2, both), "/Type/Pages/Parent 2 0 R" + BOX + FONT)),
                arguments("a page that is also a list", pdf(list(2, both), page + "/Kids[]")),
                arguments("a count of none", pdf(list(0, both), page)),
                arguments("a count below none", pdf(list(-5, both), page)),
                arguments("a count too high", pdf(list(9999, both), page)),
                arguments("a wrong count further in", pdf(list(2, "7 0 R 4 0 R"), page,
                        "<</Type/Pages/Parent 2 0 R/Count 7/Kids[3 0 R]>>")),
                arguments("a list that contains itself", pdf(list(3, "3 0 R 2 0 R 4 0 R"), page)),
                arguments("fonts from a list with no label", pdf("/Count 2/Kids[" + both + "]" + BOX + FONT,
                        "/Type/Page/Parent 2 0 R")),
                arguments("fonts from a list the page does not name", pdf(list(2, both) + BOX + FONT, "/Type/Page")),
                arguments("fonts from a list the page is not in", pdf(list(2, both), "/Type/Page/Parent 7 0 R",
                        "<</Type/Pages" + BOX + FONT + ">>")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("misleading")
    void everyPageIsRead(String what, byte[] pdf) throws IOException {
        PdfScannerService.PdfData data = service.processPdf(pdf, List.of());

        String text = data.extractedText();
        assertTrue(text.contains("First words"), text);
        assertTrue(text.indexOf("Second words") > text.indexOf("First words"), text);
        assertEquals(List.of("Page 1", "Page 2"), data.textSections().stream().map(TextSection::location).toList());
        assertEquals(List.of(1), data.previewPageNumbers());
        assertEquals(List.of(), data.limitations());
    }

    @Test
    void pagesAreCountedRatherThanTheirNumberBelieved() {
        byte[] pdf = pdf(list(1, "3 0 R ".repeat(51)), "/Type/Page");

        assertThrows(ScanLimitException.class, () -> service.processPdf(pdf, List.of()));
    }

    @Test
    void aMissingPageKeepsItsNumber() throws IOException {
        try (PDDocument document = new PDDocument()) {
            PDPage last = new PDPage();
            document.addPage(new PDPage());
            document.getPages().getCOSObject().getCOSArray(COSName.KIDS).add(COSNull.NULL);
            document.addPage(last);

            assertEquals(3, PageList.rebuild(document));
            assertSame(last.getCOSObject(), document.getPage(2).getCOSObject());
        }
    }

    @Test
    void listsWithinListsCanGoVeryDeep() throws IOException {
        try (PDDocument document = new PDDocument()) {
            COSDictionary list = document.getPages().getCOSObject();
            list.setItem(COSName.ROTATE, COSInteger.get(90));
            for (int i = 0; i < 100_000; i++) {
                COSDictionary inner = new COSDictionary();
                inner.setItem(COSName.PARENT, list);
                list.setItem(COSName.KIDS, new COSArray(List.of(inner)));
                list = inner;
            }
            list.setItem(COSName.TYPE, COSName.PAGE);

            assertEquals(1, PageList.rebuild(document));
            assertEquals(90, document.getPage(0).getRotation());
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"2 0 R 2 0 R", ""})
    void aListWithNoPagesIsRefused(String kids) {
        UnscannableFileException refused = assertThrows(UnscannableFileException.class,
                () -> service.processPdf(pdf(list(40, kids), "/Type/Page"), List.of()));

        assertTrue(refused.getMessage().contains("no pages"), refused.getMessage());
    }
}
