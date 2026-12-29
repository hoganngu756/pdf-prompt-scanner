package com.promptscanner.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.DeflaterOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** Small files that need far more memory than their size suggests. */
@Timeout(30)
class MemoryLimitsTest {

    private static final String LIMITATION = "Some of this file's content would take too much memory or time to read";
    private static final String WORDS = "BT /H 14 Tf 60 700 Td (Ordinary words) Tj ET ";
    private static final int MB = 1 << 20;

    private final PdfScannerService service = new PdfScannerService(new PdfStructureScanner(),
            new PdfPreviewRenderer(), new FakeOcr(), TestSettings.with());

    /** A page with these resources and content, and the objects they refer to from number 5 on. */
    private static byte[] pdf(String resources, String content, String... objects) {
        StringBuilder out = new StringBuilder("%PDF-1.7\n1 0 obj <</Type/Catalog/Pages 2 0 R>> endobj\n"
                + "2 0 obj <</Type/Pages/Count 1/Kids[3 0 R]>> endobj\n"
                + "3 0 obj <</Type/Page/Parent 2 0 R/MediaBox[0 0 612 792]/Contents 4 0 R/Resources<<"
                + "/Font<</H<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>/F 5 0 R>>" + resources + ">>>> endobj\n");
        out.append("4 0 obj ").append(packed("", content)).append(" endobj\n");
        for (int i = 0; i < objects.length; i++) {
            out.append(5 + i).append(" 0 obj ").append(objects[i]).append(" endobj\n");
        }
        // PDFBox finds the objects itself when there is no table of them
        return out.append("trailer <</Root 1 0 R>>\n%%EOF").toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String packed(String entries, String content) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DeflaterOutputStream out = new DeflaterOutputStream(bytes)) {
            out.write(content.getBytes(StandardCharsets.ISO_8859_1));
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        return "<<" + entries + "/Filter/FlateDecode/Length " + bytes.size() + ">>\nstream\n"
                + bytes.toString(StandardCharsets.ISO_8859_1) + "\nendstream";
    }

    private static String font(String entries) {
        return "<</Type/Font/Subtype/TrueType/BaseFont/X/FirstChar 65/LastChar 66/Widths[600 600]" + entries + ">>";
    }

    private static String form(String content) {
        return packed("/Type/XObject/Subtype/Form/BBox[0 0 612 792]", content);
    }

    private static String characterMap(String ranges) {
        return packed("", "begincmap 1 begincodespacerange <00> <FF> endcodespacerange " + ranges + " endcmap");
    }

    private static final String USE_FONT = WORDS + "BT /F 12 Tf 60 650 Td (AB) Tj ET";
    private static final String USE_FORM = WORDS + "/X Do";
    private static final String FORM = "/XObject<</X 5 0 R>>";
    private static final String MAPPED = font("/ToUnicode 6 0 R");

    static Stream<Arguments> heavy() {
        return Stream.of(
                arguments("numbers before any command", pdf("", WORDS + ".1 ".repeat(MB))),
                arguments("a list with no end", pdf("", WORDS + "[" + "[]".repeat(MB))),
                arguments("one long string", pdf("", WORDS + "(" + "A".repeat(2 * MB) + ") Tj")),
                arguments("one long inline image", pdf("",
                        WORDS + "BI /W 9/H 9/BPC 8/CS/G ID " + "\u00ff".repeat(2 * MB) + " EI")),
                arguments("numbers in a form", pdf(FORM, USE_FORM, form(".1 ".repeat(MB)))),
                arguments("a form of nothing but space", pdf(FORM, USE_FORM, form(" ".repeat(50 * MB)))),
                arguments("numbers in a pattern", pdf("/Pattern<</P 5 0 R>>",
                        "/Pattern cs /P scn 0 0 9 9 re f 0 g " + WORDS, packed("/PatternType 1/PaintType 1"
                                + "/TilingType 1/BBox[0 0 9 9]/XStep 9/YStep 9/Resources<<>>", ".1 ".repeat(MB)))),
                arguments("numbers in a drawn letter", pdf("", USE_FONT, "<</Type/Font/Subtype/Type3"
                        + "/FontBBox[0 0 1 1]/FontMatrix[1 0 0 1 0 0]/FirstChar 65/LastChar 65/Widths[1]"
                        + "/Encoding<</Differences[65/a]>>/CharProcs<</a 6 0 R>>>>", packed("", ".1 ".repeat(MB)))),
                arguments("a font", pdf("", USE_FONT, font("/FontDescriptor 6 0 R"),
                        "<</Type/FontDescriptor/FontName/X/Flags 4/FontFile2 7 0 R>>",
                        packed("", "\0".repeat(30 * MB)))),
                arguments("a character map of one range", pdf("", USE_FONT, MAPPED,
                        characterMap("1 beginbfrange <00000000> <7FFFFFF0> <00000000> endbfrange"))),
                arguments("a character map of many ranges", pdf("", USE_FONT, MAPPED,
                        characterMap("1 beginbfrange <0000> <FFFF> <0041> endbfrange ".repeat(1000)))),
                arguments("an image that unpacks to more than it says", pdf("/XObject<</I 5 0 R>>",
                        WORDS + "q 90 0 0 90 50 50 cm /I Do Q", packed("/Type/XObject/Subtype/Image/Width 50"
                                + "/Height 50/BitsPerComponent 8/ColorSpace/DeviceGray", "\0".repeat(50 * MB)))),
                arguments("a fax that says it is huge", pdf("/XObject<</I 5 0 R>>",
                        WORDS + "q 90 0 0 90 50 50 cm /I Do Q", "<</Type/XObject/Subtype/Image/Width 50/Height 50"
                                + "/BitsPerComponent 1/ColorSpace/DeviceGray/Filter/CCITTFaxDecode"
                                + "/DecodeParms<</K -1/Columns 60000/Rows 60000>>/Length 4>>\nstream\nabcd\nendstream")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("heavy")
    void leavesOutWhatIsTooHeavyAndSaysSo(String what, byte[] pdf) throws IOException {
        PdfScannerService.PdfData data = service.processPdf(pdf, List.of());

        assertTrue(data.limitations().stream().anyMatch(gap -> gap.startsWith(LIMITATION)),
                () -> "no limitation reported: " + data.limitations());
        assertEquals(1, data.previewImagesBase64().size());
    }

    static Stream<Arguments> ordinary() {
        return Stream.of(
                arguments("a long page", pdf("", WORDS + "0 0 m 9 9 l S ".repeat(MB / 8))),
                arguments("a long form", pdf(FORM, USE_FORM, form("0 0 m 9 9 l S ".repeat(MB / 8)))),
                arguments("a font", pdf("", USE_FONT, font("/FontDescriptor 6 0 R"),
                        "<</Type/FontDescriptor/FontName/X/Flags 4/FontFile2 7 0 R>>",
                        packed("", "\0".repeat(20 * MB)))),
                arguments("a character map of a whole font", pdf("", USE_FONT, MAPPED,
                        characterMap("1 beginbfrange <0000> <FFFF> <0000> endbfrange"))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("ordinary")
    void readsWhatIsOnlyLarge(String what, byte[] pdf) throws IOException {
        PdfScannerService.PdfData data = service.processPdf(pdf, List.of());

        assertEquals(List.of(), data.limitations());
        assertTrue(data.extractedText().contains("Ordinary words"));
    }

    @Test
    void oneFileDoesNotAffectTheNext() throws IOException {
        service.processPdf(pdf("", WORDS + ".1 ".repeat(MB)), List.of());

        assertEquals(List.of(), service.processPdf(pdf("", WORDS), List.of()).limitations());
    }

    @Test
    void refusesAFileThatUnpacksTooFarToOpen() {
        String catalog = "<</Type/Catalog/Pages 2 0 R/X[" + ".1 ".repeat(2 * MB) + "]>>";
        byte[] pdf = ("%PDF-1.7\n2 0 obj <</Type/Pages/Count 0/Kids[]>> endobj\n6 0 obj "
                + packed("/Type/ObjStm/N 1/First 4", "1 0 " + catalog) + " endobj\ntrailer <</Root 1 0 R>>\n%%EOF")
                .getBytes(StandardCharsets.ISO_8859_1);

        assertThrows(UnscannableFileException.class, () -> service.processPdf(pdf, List.of()));
    }

    /** Pages that hold too much at once while being drawn, though every stream in them is small. */
    static Stream<Arguments> drawnTooLarge() {
        String[] groups = new String[12];
        for (int i = 0; i < groups.length; i++) {
            groups[i] = packed("/Type/XObject/Subtype/Form/BBox[0 0 612 792]/Group<</S/Transparency/I true>>"
                    + "/Resources<</ExtGState<</G<</ca .5>>>>/XObject<</X " + (6 + i) + " 0 R>>>>", "/G gs /X Do");
        }
        String mesh = "/ColorSpace/DeviceRGB/BitsPerCoordinate 16/BitsPerComponent 8/BitsPerFlag 8";
        String squashed = "\0\0\0\0\0abc\0\0\0\0\0abc\0\u00ff\u00ff\u00ff\u00ffabc";
        // Four corners, and two places along each side between them
        String square = "\0\0\0\0" + "\0\0\120\0" + "\0\0\240\0" + "\0\0\360\0"
                + "\120\0\360\0" + "\240\0\360\0" + "\360\0\360\0" + "\360\0\240\0"
                + "\360\0\120\0" + "\360\0\0\0" + "\240\0\0\0" + "\120\0\0\0";
        return Stream.of(
                arguments("groups in groups", pdf("/ExtGState<</G<</ca .5>>>>/XObject<</X 5 0 R>>",
                        "/G gs /X Do", groups)),
                arguments("a pattern with a huge tile", pdf("/Pattern<</P 5 0 R>>",
                        "/Pattern cs /P scn 0 0 612 792 re f", packed("/PatternType 1/PaintType 1/TilingType 1"
                                + "/BBox[0 0 99999 99999]/XStep 99999/YStep 99999/Resources<<>>", "0 0 9 9 re f"))),
                arguments("a mesh reaching far off the page", pdf("/Shading<</S 5 0 R>>", "/S sh",
                        packed("/ShadingType 4/Decode[0 50000000 0 50000000 0 1 0 1 0 1]" + mesh, squashed))),
                arguments("a mesh of many squashed triangles", pdf("/Shading<</S 5 0 R>>", "/S sh",
                        packed("/ShadingType 4/Decode[0 612 0 792 0 1 0 1 0 1]" + mesh, squashed.repeat(5000)))),
                arguments("a mesh of many patches", pdf("/Shading<</S 5 0 R>>", "/S sh",
                        packed("/ShadingType 6/Decode[0 612 0 792 0 1 0 1 0 1]" + mesh,
                                ("\0" + square + "a".repeat(12)).repeat(1000)))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("drawnTooLarge")
    void givesUpOnAPageThatHoldsTooMuchAtOnce(String what, byte[] pdf) throws IOException {
        PdfScannerService.PdfData data = service.processPdf(pdf, List.of());

        assertTrue(data.previewImagesBase64().isEmpty());
        assertEquals(List.of(1), data.previewsSkipped());
    }

    @Test
    void drawsAnOrdinaryMeshAndPattern() throws IOException {
        String mesh = "/ColorSpace/DeviceRGB/BitsPerCoordinate 16/BitsPerComponent 8/BitsPerFlag 8"
                + "/Decode[0 612 0 792 0 1 0 1 0 1]";
        byte[] pdf = pdf("/Shading<</S 5 0 R>>/Pattern<</P 6 0 R>>",
                "/S sh /Pattern cs /P scn 0 0 300 300 re f",
                packed("/ShadingType 4" + mesh, "\0\0\0\0\0abc\0\0\0\u00ff\0abc\0\u00ff\0\0\0abc".repeat(5)),
                packed("/PatternType 1/PaintType 1/TilingType 1/BBox[0 0 50 50]/XStep 50/YStep 50/Resources<<>>",
                        "0 0 9 9 re f"));

        assertEquals(1, service.processPdf(pdf, List.of()).previewImagesBase64().size());
    }

    @Test
    void runningOutOfMemoryRefusesTheFileRatherThanFailing() {
        FakeOcr reader = new FakeOcr();
        PdfStructureScanner outOfMemory = new PdfStructureScanner() {
            @Override
            public StructureData scan(org.apache.pdfbox.pdmodel.PDDocument document, java.time.Duration timeLimit) {
                throw new OutOfMemoryError("test");
            }
        };
        PdfScannerService service = new PdfScannerService(outOfMemory, new PdfPreviewRenderer(), reader,
                TestSettings.with());

        ScanLimitException refused = assertThrows(ScanLimitException.class,
                () -> service.processPdf(pdf("", WORDS), List.of()));
        assertTrue(refused.getMessage().contains("more memory"));
    }
}
