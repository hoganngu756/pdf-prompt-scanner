package com.promptscanner.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class FormPictureTest {

    static byte[] file(BufferedImage image, String format) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, format, out), format);
        return out.toByteArray();
    }

    private static BufferedImage picture(int width, int height) {
        return new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
    }

    @ParameterizedTest
    @ValueSource(strings = {"png", "jpg", "gif", "bmp", "tif"})
    void readsTheKindsOfPictureAFormHolds(String format) throws IOException {
        FormPicture picture = FormPicture.open(file(picture(40, 20), format));

        assertEquals(40, picture.width());
        assertEquals(20, picture.height());
        assertFalse(picture.isTooLarge());
        assertEquals(40, picture.decode().getWidth());
    }

    @Test
    void seeThroughPartsBecomeWhite() throws IOException {
        BufferedImage letters = new BufferedImage(20, 20, BufferedImage.TYPE_INT_ARGB);
        letters.setRGB(5, 5, 0xFF000000);

        BufferedImage read = FormPicture.open(file(letters, "png")).decode();

        assertEquals(0xFFFFFFFF, read.getRGB(0, 0));
        assertEquals(0xFF000000, read.getRGB(5, 5));
    }

    /** The size a file gives is all it takes to ask for the memory, so it is checked before decoding. */
    @Test
    void aPictureThatWouldTakeTooMuchMemoryIsTooLarge() throws IOException {
        byte[] png = file(picture(40, 20), "png");
        ByteBuffer.wrap(png).putInt(16, 50_000).putInt(20, 50_000);
        byte[] bmp = file(picture(40, 20), "bmp");
        ByteBuffer.wrap(bmp).order(ByteOrder.LITTLE_ENDIAN).putInt(18, 50_000).putInt(22, 50_000);
        // Within the limit on pixels, at 8 bytes for each
        byte[] deep = file(picture(40, 20), "png");
        ByteBuffer.wrap(deep).putInt(16, 3_000).putInt(20, 3_000);
        deep[24] = 16;
        deep[25] = 6;

        assertTrue(FormPicture.open(png).isTooLarge());
        assertThrows(IOException.class, () -> FormPicture.open(bmp), "more pixels than it has data for");
        assertTrue(FormPicture.open(deep).isTooLarge());
    }

    /** Each pass costs time for every pixel, and one that changes nothing takes a few bytes. */
    @Test
    void aJpegWithEndlessPassesIsTooLarge() throws IOException {
        byte[] jpeg = progressive(picture(64, 64));
        assertFalse(FormPicture.open(jpeg).isTooLarge());

        int last = jpeg.length - 2;
        while (jpeg[last] != (byte) 0xFF || jpeg[last + 1] != (byte) 0xDA) {
            last--;
        }
        byte[] pass = Arrays.copyOfRange(jpeg, last, jpeg.length - 2);
        ByteArrayOutputStream many = new ByteArrayOutputStream();
        many.write(jpeg, 0, jpeg.length - 2);
        for (int i = 0; i < 200; i++) {
            many.write(pass);
        }
        many.write(jpeg, jpeg.length - 2, 2);

        assertTrue(FormPicture.open(many.toByteArray()).isTooLarge());
    }

    private static byte[] progressive(BufferedImage image) throws IOException {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        ImageWriteParam settings = writer.getDefaultWriteParam();
        settings.setProgressiveMode(ImageWriteParam.MODE_DEFAULT);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ImageOutputStream stream = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(stream);
            writer.write(null, new IIOImage(image, null, null), settings);
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }

    @Test
    void whatIsNoPictureIsRefused() throws IOException {
        byte[] wrapper = file(picture(40, 20), "bmp");
        wrapper[30] = 5;

        assertThrows(IOException.class, () -> FormPicture.open(new byte[0]));
        assertThrows(IOException.class, () -> FormPicture.open("just some words".getBytes()));
        assertThrows(IOException.class, () -> FormPicture.open(new byte[] {(byte) 0x89, 'P', 'N', 'G', 1, 2}));
        assertThrows(IOException.class, () -> FormPicture.open(new byte[] {'I', 'I', 42, 0, 1, 2}));
        assertThrows(IOException.class, () -> FormPicture.open(wrapper), "a BMP around another picture");
    }
}
