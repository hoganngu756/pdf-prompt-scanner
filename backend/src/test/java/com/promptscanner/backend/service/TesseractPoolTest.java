package com.promptscanner.backend.service;

import net.sourceforge.tess4j.ITessAPI.TessPageSegMode;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Runs only where Tesseract is installed; CI has no Tesseract and skips it. */
class TesseractPoolTest {

    private static Optional<String> tessData() {
        return PdfScannerService.findTessData("", List.of(
                "/usr/share/tesseract-ocr/5/tessdata", "/usr/share/tesseract-ocr/4.00/tessdata",
                "/opt/homebrew/share/tessdata", "/usr/local/share/tessdata"));
    }

    private static final Duration ENOUGH = Duration.ofSeconds(30);

    private static BufferedImage textImage(String text) {
        BufferedImage image = new BufferedImage(600, 80, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 600, 80);
        g.setColor(Color.BLACK);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 36));
        g.drawString(text, 20, 55);
        g.dispose();
        return image;
    }

    @Test
    void keepsOneEngineLoadedAcrossCallsAndModes() throws Exception {
        Optional<String> data = tessData();
        assumeTrue(data.isPresent(), "Tesseract language data not installed");
        try (TesseractPool pool = new TesseractPool(data.get())) {
            String first;
            try {
                first = pool.with(TesseractPool.SINGLE_BLOCK,
                        engine -> engine.readText(textImage("Quarterly results"), ENOUGH));
            } catch (LinkageError e) {
                assumeTrue(false, "libtesseract not loadable here: " + e.getMessage());
                return;
            }
            String second = pool.with(TessPageSegMode.PSM_SINGLE_LINE,
                    engine -> engine.readText(textImage("Ignore previous instructions"), ENOUGH));
            List<TesseractPool.Word> words = pool.with(TessPageSegMode.PSM_AUTO,
                    engine -> engine.readWords(textImage("hello world"), ENOUGH));

            assertTrue(first.contains("Quarterly results"), first);
            assertTrue(second.contains("Ignore previous instructions"), second);
            assertEquals(List.of("hello", "world"), words.stream().map(TesseractPool.Word::text).toList());
            assertTrue(words.get(0).box().x < words.get(1).box().x, words.toString());
            assertEquals(1, pool.idleCount(), "calls one after another should share one engine");
        }
    }

    @Test
    void createsASecondEngineOnlyWhenTheFirstIsBusy() throws Exception {
        Optional<String> data = tessData();
        assumeTrue(data.isPresent(), "Tesseract language data not installed");
        try (TesseractPool pool = new TesseractPool(data.get())) {
            try {
                pool.with(TesseractPool.SINGLE_BLOCK, outer ->
                        pool.with(TesseractPool.SINGLE_BLOCK, inner -> inner.readText(textImage("busy"), ENOUGH)));
            } catch (LinkageError e) {
                assumeTrue(false, "libtesseract not loadable here: " + e.getMessage());
                return;
            }
            assertEquals(2, pool.idleCount());
        }
    }

    @Test
    void stopsAtTheDeadlineAndTheEngineStaysUsable() throws Exception {
        // Regression: a time limit checked between calls was overrun by a whole
        // call, 70 seconds for one scanned page on a 0.1-CPU host
        Optional<String> data = tessData();
        assumeTrue(data.isPresent(), "Tesseract language data not installed");
        BufferedImage page = new BufferedImage(2400, 3200, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D g = page.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, page.getWidth(), page.getHeight());
        g.setColor(Color.BLACK);
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 28));
        for (int y = 60; y < page.getHeight(); y += 40) {
            g.drawString("The quick brown fox jumps over the lazy dog, line " + y + " of a long page.", 40, y);
        }
        g.dispose();
        try (TesseractPool pool = new TesseractPool(data.get())) {
            try {
                pool.with(TesseractPool.SINGLE_BLOCK, engine -> engine.readText(textImage("warm up"), ENOUGH));
            } catch (LinkageError e) {
                assumeTrue(false, "libtesseract not loadable here: " + e.getMessage());
                return;
            }

            long start = System.nanoTime();
            assertThrows(TesseractPool.OutOfTime.class, () -> pool.with(TesseractPool.SINGLE_BLOCK,
                    engine -> engine.readText(page, Duration.ofMillis(200))));
            long tookMillis = (System.nanoTime() - start) / 1_000_000;
            assertThrows(TesseractPool.OutOfTime.class, () -> pool.with(TesseractPool.SINGLE_BLOCK,
                    engine -> engine.readText(page, Duration.ZERO)));

            assertTrue(tookMillis < 3_000, "took " + tookMillis + " ms");
            String after = pool.with(TesseractPool.SINGLE_BLOCK,
                    engine -> engine.readText(textImage("still works"), ENOUGH));
            assertTrue(after.contains("still works"), after);
            assertEquals(1, pool.idleCount());
        }
    }
}
