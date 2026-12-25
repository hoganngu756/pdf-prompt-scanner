package com.promptscanner.backend.service;

import jakarta.annotation.PreDestroy;
import net.sourceforge.tess4j.ITessAPI.TessPageSegMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.awt.image.BufferedImage;
import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** OCR with Tesseract, or a clean failure where its language data is missing. */
@Component
class TesseractReader implements OcrReader {

    private static final Logger log = LoggerFactory.getLogger(TesseractReader.class);

    /** Where Linux packages and Homebrew put the language data. */
    private static final List<String> TESSDATA_DIRS = List.of(
            "/usr/share/tesseract-ocr/5/tessdata",
            "/usr/share/tesseract-ocr/4.00/tessdata",
            "/usr/share/tessdata",
            "/opt/homebrew/share/tessdata",
            "/usr/local/share/tessdata");

    /** Null when there is no language data. */
    private final TesseractPool pool;

    TesseractReader(@Value("${ocr.tessdata.path:}") String tessDataPath) {
        // Checked here because libtesseract does not fail cleanly without its
        // data: it segfaults, which kills the server and no catch block can stop.
        Optional<String> dataDir = findTessData(tessDataPath, TESSDATA_DIRS);
        if (dataDir.isPresent()) {
            log.info("OCR language data: {}", dataDir.get());
        } else {
            log.error("OCR is off: no eng.traineddata in '{}' or the usual directories.", tessDataPath);
        }
        pool = dataDir.map(TesseractPool::new).orElse(null);
    }

    /** The first directory that really holds the English data, the configured one first. */
    static Optional<String> findTessData(String configured, List<String> fallbacks) {
        List<String> candidates = new ArrayList<>();
        if (configured != null && !configured.isBlank()) {
            candidates.add(configured.trim());
        }
        candidates.addAll(fallbacks);
        return candidates.stream()
                .filter(dir -> new File(dir, "eng.traineddata").isFile())
                .findFirst();
    }

    @Override
    public String readImage(BufferedImage image, Duration timeLeft) throws Exception {
        return pool().with(TesseractPool.SINGLE_BLOCK, engine -> engine.readText(image, timeLeft));
    }

    /**
     * Works out the page's layout (mode 3): mode 6, used for images, reads the
     * page as one block of text and misses most of a figure.
     */
    @Override
    public List<InvisibleTextCheck.OcrWord> readWords(BufferedImage page, Duration timeLeft) throws Exception {
        return pool().with(TessPageSegMode.PSM_AUTO, engine -> engine.readWords(page, timeLeft).stream()
                .map(word -> new InvisibleTextCheck.OcrWord(word.text(), word.box()))
                .toList());
    }

    @Override
    public String readLine(BufferedImage crop, Duration timeLeft) throws Exception {
        return pool().with(TessPageSegMode.PSM_SINGLE_LINE, engine -> engine.readText(crop, timeLeft));
    }

    private TesseractPool pool() {
        if (pool == null) {
            throw new UnsatisfiedLinkError("Tesseract language data not found");
        }
        return pool;
    }

    @PreDestroy
    void close() {
        if (pool != null) {
            pool.close();
        }
    }
}
