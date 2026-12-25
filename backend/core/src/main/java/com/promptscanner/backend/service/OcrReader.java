package com.promptscanner.backend.service;

import java.awt.image.BufferedImage;
import java.time.Duration;
import java.util.List;

/**
 * Reads text from pictures, taking no longer than {@code timeLeft}
 * ({@link TesseractPool.OutOfTime} otherwise). A seam so tests don't depend on a
 * native Tesseract, whose absence shows up as a {@link LinkageError}.
 */
interface OcrReader {

    /** The text of an image found in the document. */
    String readImage(BufferedImage image, Duration timeLeft) throws Exception;

    /** The words of a whole drawn page, whatever its layout. */
    List<InvisibleTextCheck.OcrWord> readWords(BufferedImage page, Duration timeLeft) throws Exception;

    /** A crop holding a single line of text. */
    String readLine(BufferedImage crop, Duration timeLeft) throws Exception;
}
