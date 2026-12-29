package com.promptscanner.backend.service;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Iterator;

/**
 * A picture inside an XFA form: a whole PNG, JPEG, GIF, BMP or TIFF file, unlike
 * the pictures on a PDF's pages. Its size is known before any of it is decoded.
 */
final class FormPicture {

    /** Bytes of decoded picture, so that 16 bits a colour cannot double what a pixel limit allows. */
    private static final long MAX_DECODED_BYTES = ImageBudget.MAX_IMAGE_PIXELS * 4;
    /** Passes over the picture in a JPEG. Ordinary ones make about 10, each costing time for every pixel. */
    private static final int MAX_JPEG_PASSES = 100;

    private final byte[] file;
    private final String format;
    private final int width;
    private final int height;
    private final boolean tooLarge;

    private FormPicture(byte[] file, String format, ImageReader reader) throws IOException {
        this.file = file;
        this.format = format;
        width = reader.getWidth(0);
        height = reader.getHeight(0);
        Iterator<ImageTypeSpecifier> types = reader.getImageTypes(0);
        // A JPEG in colours Java has no name for lists none, and fails when decoded
        int bits = types.hasNext() ? types.next().getColorModel().getPixelSize() : 32;
        // A tile is decoded whole, even where it reaches past the picture
        long pixels = Math.max((long) width * height, (long) reader.getTileWidth(0) * reader.getTileHeight(0));
        tooLarge = pixels > ImageBudget.MAX_IMAGE_PIXELS || pixels * bits / 8 > MAX_DECODED_BYTES
                || format.equals("jpeg") && jpegPasses(file) > MAX_JPEG_PASSES;
    }

    /** @throws IOException if it is not a picture that can be read */
    static FormPicture open(byte[] file) throws IOException {
        String format = formatOf(file);
        if (format == null || format.equals("bmp") && holdsAnotherPicture(file)) {
            throw new IOException("Not a known kind of picture");
        }
        return reading(file, format, reader -> new FormPicture(file, format, reader));
    }

    /** By its first bytes, or null. */
    static String formatOf(byte[] file) {
        if (startsWith(file, 0x89, 'P', 'N', 'G')) return "png";
        if (startsWith(file, 0xFF, 0xD8, 0xFF)) return "jpeg";
        if (startsWith(file, 'G', 'I', 'F', '8')) return "gif";
        if (startsWith(file, 'B', 'M')) return "bmp";
        if (startsWith(file, 'I', 'I', 42, 0) || startsWith(file, 'M', 'M', 0, 42)) return "tiff";
        return null;
    }

    int width() {
        return width;
    }

    int height() {
        return height;
    }

    /** Whether decoding it would take too much memory or time. */
    boolean isTooLarge() {
        return tooLarge;
    }

    /** The picture, on white where it is see-through, as black letters on nothing would come out black on black. */
    BufferedImage decode() throws IOException {
        BufferedImage picture = reading(file, format, reader -> reader.read(0));
        if (!picture.getColorModel().hasAlpha()) {
            return picture;
        }
        BufferedImage onWhite = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D canvas = onWhite.createGraphics();
        canvas.drawImage(picture, 0, 0, Color.WHITE, null);
        canvas.dispose();
        return onWhite;
    }

    private interface Reading<T> {
        T from(ImageReader reader) throws IOException;
    }

    private static <T> T reading(byte[] file, String format, Reading<T> work) throws IOException {
        ImageReader reader = javaReader(format);
        try (ImageInputStream in = new MemoryCacheImageInputStream(new ByteArrayInputStream(file))) {
            // Without its metadata, which can unpack to far more than the picture
            reader.setInput(in, true, true);
            return work.from(reader);
        } catch (RuntimeException e) {
            // How these readers meet much of what is damaged
            throw new IOException(e);
        } finally {
            reader.dispose();
        }
    }

    /** Java's own reader, as the OCR library brings others for the same formats. */
    private static ImageReader javaReader(String format) throws IOException {
        for (Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName(format); readers.hasNext(); ) {
            ImageReader reader = readers.next();
            if (reader.getClass().getName().startsWith("com.sun.imageio.")) {
                return reader;
            }
        }
        throw new IOException("No reader for " + format);
    }

    /** A BMP can be a wrapper around a JPEG or PNG, whose size need not be the one the BMP gives. */
    private static boolean holdsAnotherPicture(byte[] bmp) {
        return bmp.length > 30 && bmp[14] >= 40 && (bmp[30] == 4 || bmp[30] == 5);
    }

    private static int jpegPasses(byte[] jpeg) {
        int passes = 0;
        for (int i = 0; i + 1 < jpeg.length; i++) {
            if (jpeg[i] == (byte) 0xFF && jpeg[i + 1] == (byte) 0xDA) {
                passes++;
            }
        }
        return passes;
    }

    private static boolean startsWith(byte[] file, int... start) {
        if (file.length < start.length) {
            return false;
        }
        for (int i = 0; i < start.length; i++) {
            if (file[i] != (byte) start[i]) {
                return false;
            }
        }
        return true;
    }
}
