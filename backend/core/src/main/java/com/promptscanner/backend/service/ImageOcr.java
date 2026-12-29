package com.promptscanner.backend.service;

import com.promptscanner.backend.config.ScannerSettings;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Dimension;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Reads the text inside a document's images.
 *
 * OCR is best-effort, but its gaps are reported, not swallowed. Every image in
 * the document is counted -- including those nested in forms, inline in the
 * content stream, or listed but never drawn (see PageImageFinder), and those
 * past the page and image caps -- so a document with a payload in an image on
 * page 6, or on a host with no Tesseract, is inconclusive rather than clean.
 *
 * When the native Tesseract library is missing or fails to initialise, tess4j
 * throws a LinkageError (ExceptionInInitializerError, UnsatisfiedLinkError) --
 * an Error, not an Exception. It is caught here so a document with images is
 * still scanned by the layers that don't depend on OCR, instead of failing
 * with a 500.
 */
final class ImageOcr {

    private static final Logger log = LoggerFactory.getLogger(ImageOcr.class);

    /** An image narrower or shorter than this cannot hold a legible character. */
    static final int MIN_TEXT_IMAGE_SIDE = 8;

    private final OcrReader reader;
    private final ScannerSettings settings;

    ImageOcr(OcrReader reader, ScannerSettings settings) {
        this.reader = reader;
        this.settings = settings;
    }

    /**
     * OCR output plus whatever it could not cover.
     *
     * @param limitsReached images were left unread because time or the image cap ran out
     */
    record Result(String text, List<String> limitations, List<TextSection> sections, boolean limitsReached) {}

    /** @param formPictures files of the pictures in the document's XFA form, read after those on its pages */
    Result read(PDDocument document, List<byte[]> formPictures, ScanTime time) {
        OcrPass pass = new OcrPass(Instant.now().plus(time.forCheck(settings.ocr().timeLimit())));
        // Shared across pages, so an image repeated on every page is read once
        Set<COSBase> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        int incompletePages = 0;
        // The search does not count the time OCR takes against its own limit, but
        // the file's deadline still ends it, or the two together could run past that
        OperatorBudget budget = new OperatorBudget(
                time.forCheck(settings.scan().imageSearchTimeLimit()), time::isOver);

        for (int i = 0; i < document.getNumberOfPages(); i++) {
            int pageNumber = i + 1;
            try {
                if (!PageImageFinder.forEachImage(document.getPage(i), seen, budget,
                        image -> budget.excluding(() -> pass.offer(image, pageNumber)))) {
                    log.warn("Image search on page {} exceeded the content stream budget.", i + 1);
                    incompletePages++;
                }
            } catch (Exception e) {
                // Images found before the failure were still offered; the rest of
                // the page is unknown, which the report has to say.
                log.warn("Could not fully enumerate images on page {}: {}", i + 1, e.getMessage());
                incompletePages++;
            }
        }

        formPictures.forEach(pass::offer);

        return new Result(pass.text.toString(), pass.limitations(incompletePages), pass.sections,
                pass.skipped() > 0 || (incompletePages > 0 && budget.isOutOfTime()));
    }

    /**
     * The size an image comes out at, which is its mask's if that is larger: one
     * black pixel behind a mask in the shape of letters is a picture of words.
     */
    private static Dimension drawnSize(PDImage image) {
        Dimension size = new Dimension(image.getWidth(), image.getHeight());
        if (image instanceof PDImageXObject withMask) {
            try {
                for (PDImageXObject mask : new PDImageXObject[] {withMask.getSoftMask(), withMask.getMask()}) {
                    if (mask != null) {
                        size.setSize(Math.max(size.width, mask.getWidth()), Math.max(size.height, mask.getHeight()));
                    }
                }
            } catch (IOException e) {
                // Damaged: decoding it finds that out, and reports it
                log.debug("Could not look up an image's mask: {}", e.getMessage());
            }
        }
        return size;
    }

    private interface Decoder {
        BufferedImage decode() throws Exception;
    }

    /** Running totals for one document's OCR, fed one image at a time. */
    private final class OcrPass {
        final StringBuilder text = new StringBuilder();
        final List<TextSection> sections = new ArrayList<>();
        final Instant deadline;
        int total;
        int attempted;
        int failed;
        int oversized;
        /** Too small to hold a character: plot markers, rules, 1x1 spacers. Not a gap in coverage. */
        int tooSmall;
        boolean unavailable;

        OcrPass(Instant deadline) {
            this.deadline = deadline;
        }

        void offer(PDImage image, int pageNumber) {
            boolean tooLarge = ImageBudget.exceeds(image);
            Dimension size = tooLarge ? new Dimension() : drawnSize(image);
            offer(tooLarge, size.width, size.height, image::getImage, "Image on page " + pageNumber);
        }

        void offer(byte[] formPicture) {
            FormPicture picture;
            try {
                picture = FormPicture.open(formPicture);
            } catch (IOException e) {
                log.warn("Could not open an image in the XFA form: {}", e.getMessage());
                total++;
                attempted++;
                failed++;
                return;
            }
            offer(picture.isTooLarge(), picture.width(), picture.height(), picture::decode, "Image in the XFA form");
        }

        private void offer(boolean tooLarge, int width, int height, Decoder decoder, String location) {
            total++;
            // Checked before decoding, and before the caps: an image this size is
            // never read, wherever it sits, and the report should say why.
            if (tooLarge) {
                oversized++;
                return;
            }
            if (width < MIN_TEXT_IMAGE_SIDE || height < MIN_TEXT_IMAGE_SIDE) {
                tooSmall++;
                return;
            }
            Duration timeLeft = Duration.between(Instant.now(), deadline);
            int maxImages = settings.ocr().maxImages();
            if (unavailable || (maxImages > 0 && attempted >= maxImages) || timeLeft.isNegative() || timeLeft.isZero()) {
                return;
            }
            attempted++;
            // Views of one image mostly read the same, and each line is wanted once
            Set<String> lines = new LinkedHashSet<>();
            try {
                for (BufferedImage view : SeeThroughImage.views(decoder.decode())) {
                    lines.addAll(reader.readImage(view, Duration.between(Instant.now(), deadline)).lines().toList());
                }
            } catch (LinkageError e) {
                TesseractPool.reportUnavailable(log, e);
                unavailable = true;
                attempted--;
            } catch (TesseractPool.OutOfTime e) {
                // Stopped partway: the image counts as not read
                attempted--;
            } catch (Exception e) {
                // One unreadable image should not abandon the remaining ones
                log.warn("OCR error on an image: {}", e.getMessage());
                failed++;
            }
            // Even if a later view of the image could not be read
            if (!lines.isEmpty()) {
                String read = String.join("\n", lines);
                text.append(read).append("\n");
                sections.add(new TextSection(location, read));
            }
        }

        /** @param incompletePages pages whose images could not all be found */
        List<String> limitations(int incompletePages) {
            List<String> limitations = new ArrayList<>();
            if (unavailable) {
                limitations.add(String.format(
                        "OCR is unavailable, so text inside %,d of %,d images was not examined.",
                        total - (attempted - failed), total));
            } else {
                if (skipped() > 0) {
                    log.info("OCR limited to {} of {} images.", attempted, total);
                    limitations.add(String.format(
                            "OCR read %,d of %,d images before reaching its limit, so text inside the other %,d "
                                    + "was not examined.",
                            attempted, total - tooSmall, skipped()));
                }
                if (failed > 0) {
                    limitations.add(String.format(
                            "%,d of %,d images could not be read for OCR, so any text inside them was not examined.",
                            failed, total));
                }
                if (oversized > 0) {
                    limitations.add(String.format(
                            "%,d of %,d images were too large (over %,d megapixels) or too complex to read, so any text inside them "
                                    + "was not examined.",
                            oversized, total, ImageBudget.MAX_IMAGE_PIXELS / 1_000_000));
                }
            }
            if (incompletePages > 0) {
                limitations.add(String.format(
                        "Images on %,d %s could not be fully enumerated, so text inside them may not have been examined.",
                        incompletePages, incompletePages == 1 ? "page" : "pages"));
            }
            return limitations;
        }

        /** Images left unread because time or the image cap ran out. */
        int skipped() {
            return unavailable ? 0 : total - oversized - tooSmall - attempted;
        }
    }
}
