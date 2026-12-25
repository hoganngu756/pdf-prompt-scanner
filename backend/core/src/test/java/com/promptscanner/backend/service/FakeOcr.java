package com.promptscanner.backend.service;

import java.awt.image.BufferedImage;
import java.time.Duration;
import java.util.List;

/** OCR whose answers a test sets; as unavailable as on a host with no Tesseract until it does. */
final class FakeOcr implements OcrReader {

    @FunctionalInterface
    interface ImageReader {
        String read(BufferedImage image) throws Exception;
    }

    ImageReader images = image -> {
        throw new UnsatisfiedLinkError("no tesseract");
    };
    InvisibleTextCheck.WordReader words = (page, timeLeft) -> {
        throw new UnsatisfiedLinkError("no tesseract");
    };
    InvisibleTextCheck.LineReader lines = (crop, timeLeft) -> {
        throw new UnsatisfiedLinkError("no tesseract");
    };

    @Override
    public String readImage(BufferedImage image, Duration timeLeft) throws Exception {
        return images.read(image);
    }

    @Override
    public List<InvisibleTextCheck.OcrWord> readWords(BufferedImage page, Duration timeLeft) throws Exception {
        return words.read(page, timeLeft);
    }

    @Override
    public String readLine(BufferedImage crop, Duration timeLeft) throws Exception {
        return lines.read(crop, timeLeft);
    }
}
