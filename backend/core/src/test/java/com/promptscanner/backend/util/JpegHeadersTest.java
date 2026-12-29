package com.promptscanner.backend.util;

import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.graphics.color.PDDeviceRGB;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.junit.jupiter.api.Test;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

public class JpegHeadersTest {

    /** A progressive JPEG whose last pass is repeated {@code extraPasses} times. */
    public static byte[] jpeg(int width, int height, int extraPasses) throws IOException {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        ImageWriteParam settings = writer.getDefaultWriteParam();
        settings.setProgressiveMode(ImageWriteParam.MODE_DEFAULT);
        ByteArrayOutputStream plain = new ByteArrayOutputStream();
        try (ImageOutputStream stream = ImageIO.createImageOutputStream(plain)) {
            writer.setOutput(stream);
            writer.write(null, new IIOImage(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), null, null),
                    settings);
        } finally {
            writer.dispose();
        }
        byte[] jpeg = plain.toByteArray();
        int end = jpeg.length - 2;
        int last = end;
        while (jpeg[last] != (byte) 0xFF || jpeg[last + 1] != (byte) 0xDA) {
            last--;
        }
        ByteArrayOutputStream repeated = new ByteArrayOutputStream();
        repeated.write(jpeg, 0, end);
        for (int i = 0; i < extraPasses; i++) {
            repeated.write(jpeg, last, end - last);
        }
        repeated.write(jpeg, end, 2);
        return repeated.toByteArray();
    }

    @Test
    void anOrdinaryProgressiveJpegIsNotTooSlow() throws IOException {
        JpegHeaders headers = JpegHeaders.of(jpeg(3000, 3300, 0));

        assertEquals(3000L * 3300, headers.pixels());
        assertFalse(headers.isTooSlow());
    }

    @Test
    void manyPassesAreTooSlowOnlyOverManyPixels() throws IOException {
        assertTrue(JpegHeaders.of(jpeg(3000, 3000, 50)).isTooSlow());
        assertFalse(JpegHeaders.of(jpeg(100, 100, 50)).isTooSlow());
        assertTrue(JpegHeaders.of(jpeg(1000, 1000, 400)).isTooSlow());
    }

    /** Cameras put a small copy of the photo in its headers, and software may append another. */
    @Test
    void countsOnlyThePictureItself() throws IOException {
        byte[] photo = jpeg(64, 64, 0);
        byte[] other = jpeg(3000, 3000, 50);
        ByteArrayOutputStream both = new ByteArrayOutputStream();
        both.write(photo, 0, 2);
        both.write(new byte[] {(byte) 0xFF, (byte) 0xE1, (byte) (other.length + 2 >> 8), (byte) (other.length + 2)});
        assertTrue(other.length + 2 < 65_536, "fits in a header");
        both.write(other);
        both.write(photo, 2, photo.length - 2);
        both.write(other);

        JpegHeaders headers = JpegHeaders.of(both.toByteArray());

        assertEquals(64 * 64, headers.pixels());
        assertFalse(headers.isTooSlow());
    }

    @Test
    void copesWithAnything() throws IOException {
        byte[] jpeg = jpeg(64, 64, 3);
        for (int length = 0; length < jpeg.length; length++) {
            byte[] cut = Arrays.copyOf(jpeg, length);
            assertDoesNotThrow(() -> JpegHeaders.of(cut));
        }
        assertEquals(0, JpegHeaders.of("not a picture".getBytes()).pixels());
    }

    @Test
    void anImageOnAPageThatIsTooSlowIsNotDecoded() throws IOException {
        UnpackLimit.install();
        byte[] slow = jpeg(3000, 3000, 50);
        // PDFBox allows for a line feed at the start, which hides the picture from Java
        byte[] afterLineFeed = new byte[slow.length + 1];
        afterLineFeed[0] = '\n';
        System.arraycopy(slow, 0, afterLineFeed, 1, slow.length);
        try (PDDocument document = new PDDocument()) {
            for (byte[] file : new byte[][] {slow, afterLineFeed}) {
                UnpackLimit.startScan();
                assertThrows(IOException.class, () -> image(document, file, 3000, 3000).getImage());
                assertTrue(UnpackLimit.wasReached());
            }
            UnpackLimit.startScan();
            assertEquals(64, image(document, jpeg(64, 64, 50), 64, 64).getImage().getWidth());
            assertFalse(UnpackLimit.wasReached());
        }
    }

    private static PDImageXObject image(PDDocument document, byte[] jpeg, int width, int height) throws IOException {
        return new PDImageXObject(document, new ByteArrayInputStream(jpeg), COSName.DCT_DECODE, width, height, 8,
                PDDeviceRGB.INSTANCE);
    }
}
