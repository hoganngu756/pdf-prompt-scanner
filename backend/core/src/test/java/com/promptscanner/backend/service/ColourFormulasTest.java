package com.promptscanner.backend.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** Colours that take far longer to work out than the file they come from suggests. */
@Timeout(30)
class ColourFormulasTest {

    private static final String LIMITATION = "Some colours are defined by formulas too complex to work out";

    private final PdfScannerService service = new PdfScannerService(new PdfStructureScanner(),
            new PdfPreviewRenderer(), new FakeOcr(), TestSettings.with());

    /** A page with these resources and content, and the objects they refer to from number 5 on. */
    private static byte[] pdf(String resources, String content, String... objects) {
        StringBuilder out = new StringBuilder("%PDF-1.7\n");
        out.append("1 0 obj <</Type/Catalog/Pages 2 0 R>> endobj\n");
        out.append("2 0 obj <</Type/Pages/Count 1/Kids[3 0 R]>> endobj\n");
        out.append("3 0 obj <</Type/Page/Parent 2 0 R/MediaBox[0 0 612 792]/Contents 4 0 R/Resources<<")
                .append("/Font<</H<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>>>").append(resources)
                .append(">>>> endobj\n");
        out.append("4 0 obj ").append(stream("", content + " BT /H 14 Tf 60 700 Td (Ordinary words) Tj ET"))
                .append(" endobj\n");
        for (int i = 0; i < objects.length; i++) {
            out.append(5 + i).append(" 0 obj ").append(objects[i]).append(" endobj\n");
        }
        // PDFBox finds the objects itself when there is no table of them
        return out.append("trailer <</Root 1 0 R>>\n%%EOF").toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String stream(String entries, String content) {
        return "<<" + entries + "/Length " + content.length() + ">>\nstream\n" + content + "\nendstream";
    }

    private static String program(int inputs, int outputs, String body) {
        return stream("/FunctionType 4/Domain[" + "0 1 ".repeat(inputs) + "]/Range[" + "0 1 ".repeat(outputs) + "]",
                "{" + body + "}");
    }

    private static final String PAGE_SHADING = "/Shading<</S<</ShadingType 1/ColorSpace/DeviceRGB"
            + "/Matrix[612 0 0 792 0 0]/Function 5 0 R>>>>";
    private static final String SPOT = "/ColorSpace<</C[/Separation/Gold/DeviceRGB 5 0 R]>>";

    /** Within the limit, but more than there is time for on every pixel of a page. */
    private static final String SLOW = "sin cos exch ".repeat(3_000) + "pop dup dup";

    static Stream<Arguments> costly() {
        String doubling = "1 pop";
        for (int i = 0; i < 60; i++) {
            doubling = "{" + doubling + "} dup";
        }
        StringBuilder colorants = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            colorants.append("/k").append(i).append("[/Separation/k").append(i).append(" %s]");
        }
        String[] nested = new String[12];
        for (int i = 0; i < 9; i++) {
            nested[i] = "[/DeviceN[/k0/k1/k2/k3/k4/k5/k6/k7/k8/k9]/DeviceRGB 16 0 R<</Colorants<<"
                    + colorants.toString().replace("%s", i == 8 ? "/DeviceRGB 14 0 R" : (6 + i) + " 0 R 15 0 R") + ">>>>]";
        }
        nested[9] = program(1, 3, "dup dup");
        nested[10] = program(1, 10, "dup ".repeat(9));
        nested[11] = program(10, 3, "pop ".repeat(7));
        return Stream.of(
                arguments("a very long program", pdf(PAGE_SHADING, "/S sh",
                        program(2, 3, "sin cos exch ".repeat(20_000) + "pop dup dup"))),
                arguments("procedures that double", pdf(SPOT, "/C cs 0.5 scn", program(1, 3, doubling))),
                arguments("a stack that doubles", pdf(SPOT, "/C cs 0.5 scn",
                        program(1, 3, "dup ".repeat(100) + "100 copy ".repeat(3_000) + "100000 1 roll ".repeat(20_000)))),
                arguments("a table with twenty inputs", pdf(
                        "/ColorSpace<</C[/DeviceN[" + "/x ".repeat(20) + "]/DeviceRGB 5 0 R]>>",
                        ("/C cs " + "0.5 ".repeat(20) + "scn 0 0 9 9 re f ").repeat(50),
                        stream("/FunctionType 0/BitsPerSample 8/Domain[" + "0 1 ".repeat(20) + "]/Range[0 1 0 1 0 1]/Size["
                                + "2 ".repeat(20) + "]", "x"))),
                arguments("a table far larger than its data", pdf("/ColorSpace<</C[/DeviceN[/a/b/c]/DeviceRGB 5 0 R]>>",
                        "/C cs 0.5 0.5 0.5 scn 0 0 9 9 re f", stream("/FunctionType 0/BitsPerSample 8"
                                + "/Domain[0 1 0 1 0 1]/Range[0 1 0 1 0 1]/Size[400 400 400]", "x"))),
                arguments("spot colours made of spot colours", pdf("/ColorSpace<</C 5 0 R>>",
                        "/C cs " + "0.5 ".repeat(10) + "scn", nested)),
                arguments("a function that contains itself", pdf(SPOT, "/C cs 0.5 scn",
                        "<</FunctionType 3/Domain[0 1]/Bounds[]/Encode[0 1]/Functions[5 0 R]>>")),
                arguments("a slow soft mask", pdf("/ExtGState<</G<</SMask<</S/Luminosity/G 6 0 R/TR 5 0 R>>>>>>",
                        "/G gs 0 0 612 792 re f", program(1, 1, "sin cos ".repeat(2_500)),
                        stream("/Type/XObject/Subtype/Form/BBox[0 0 612 792]/Group<</S/Transparency/CS/DeviceGray>>",
                                "0.5 g 0 0 612 792 re f"))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("costly")
    void aCostlyFormulaIsReportedAndNotRun(String name, byte[] pdf) throws IOException {
        PdfScannerService.PdfData data = service.processPdf(pdf, List.of());

        assertTrue(data.limitations().stream().anyMatch(gap -> gap.startsWith(LIMITATION)), data.limitations()::toString);
        assertTrue(data.extractedText().contains("Ordinary words"), "the rest is still read");
    }

    static Stream<Arguments> slowShadings() {
        String pattern = "/Pattern<</P<</PatternType 2/Shading<</ShadingType 1/ColorSpace/DeviceRGB"
                + "/Matrix[612 0 0 792 0 0]/Function 5 0 R>>>>>>";
        return Stream.of(
                arguments("sh", pdf(PAGE_SHADING, "/S sh", program(2, 3, SLOW))),
                arguments("pattern", pdf(pattern, "/Pattern cs /P scn 0 0 612 792 re f", program(2, 3, SLOW))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("slowShadings")
    void aShadingStopsWhenTimeRunsOut(String name, byte[] pdf) throws IOException {
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            assertEquals(0, ColourFormulas.removeCostly(doc, () -> false), "each colour alone is affordable");
            long start = System.nanoTime();

            PdfPreviewRenderer.Previews previews = new PdfPreviewRenderer().render(
                    doc, Map.of(), Map.of(), new OperatorBudget(Duration.ofMillis(300)));

            assertTrue(previews.imagesBase64().isEmpty());
            assertTrue(System.nanoTime() - start < Duration.ofSeconds(5).toNanos());
        }
    }

    /** 1000 by 1000 pixels, no two alike, in three spot colours. */
    private static byte[] spotColourImage(String formula) {
        StringBuilder pixels = new StringBuilder();
        for (int i = 0; i < 1_000_000; i++) {
            pixels.append((char) (i & 255)).append((char) (i >> 8 & 255)).append((char) (i >> 16 & 255));
        }
        return pdf("/XObject<</I 6 0 R>>", "q 500 0 0 500 50 100 cm /I Do Q", program(3, 3, formula),
                stream("/Type/XObject/Subtype/Image/Width 1000/Height 1000/BitsPerComponent 8"
                        + "/ColorSpace[/DeviceN[/a/b/c]/DeviceRGB 5 0 R]", pixels.toString()));
    }

    @Test
    void anImageWhoseColoursTakeTooLongIsLeftOut() throws IOException {
        List<String> gaps = service.processPdf(spotColourImage("sin cos exch ".repeat(1_000)), List.of()).limitations();

        assertTrue(gaps.stream().anyMatch(gap -> gap.contains("too complex to read")), gaps::toString);
        gaps = service.processPdf(spotColourImage("3 1 roll"), List.of()).limitations();
        assertTrue(gaps.stream().noneMatch(gap -> gap.contains("too complex to read")), gaps::toString);
    }

    @Test
    void anOrdinaryShadingAndSpotColourStillDraw() throws IOException {
        byte[] pdf = pdf(PAGE_SHADING + "/ColorSpace<</C[/Separation/Gold/DeviceRGB 6 0 R]>>",
                "/S sh /C cs 1 scn 100 100 100 100 re f 0 g",
                program(2, 3, "pop dup 0"), program(1, 3, "dup 0 mul exch dup 0 mul exch"));

        PdfScannerService.PdfData data = service.processPdf(pdf, List.of());

        assertEquals(List.of(), data.limitations());
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(
                Base64.getDecoder().decode(data.previewImagesBase64().getFirst().split(",")[1])));
        Color right = new Color(image.getRGB(image.getWidth() - 20, 20));
        assertTrue(right.getRed() > 230 && right.getGreen() > 230 && right.getBlue() < 20, right::toString);
        Color spot = new Color(image.getRGB((int) (150 * 150 / 72f), image.getHeight() - (int) (150 * 150 / 72f)));
        assertEquals(new Color(0, 0, 255), spot);
    }

    @Test
    void aShadingDrawnAgainGetsTheTimeOfThatDrawing() throws IOException {
        // PDFBox keeps the shading, and with it the first drawing's spent budget
        try (PDDocument doc = Loader.loadPDF(pdf("/Shading<</S 6 0 R>>", "/S sh", program(2, 3, "pop dup 0"),
                "<</ShadingType 1/ColorSpace/DeviceRGB/Matrix[612 0 0 792 0 0]/Function 5 0 R>>"))) {
            PdfPreviewRenderer renderer = new PdfPreviewRenderer();
            long[] now = {0};
            OperatorBudget first = new OperatorBudget(1_000, Duration.ofSeconds(1), () -> now[0]);
            assertEquals(1, renderer.render(doc, Map.of(), Map.of(), first).imagesBase64().size());
            now[0] = Duration.ofSeconds(2).toNanos();

            assertEquals(1, renderer.render(doc, Map.of(), Map.of(), new OperatorBudget(Duration.ofMinutes(1)))
                    .imagesBase64().size());
        }
    }
}
