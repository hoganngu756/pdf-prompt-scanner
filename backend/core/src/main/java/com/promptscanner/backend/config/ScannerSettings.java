package com.promptscanner.backend.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * The engine's settings, under {@code app}. The defaults are the server's.
 *
 * The limits keep a small shared server responsive. They are settings so the
 * command-line tool, running on the user's own machine, can lift them; a count
 * of 0 means no limit. The limits that stop a hostile PDF from exhausting memory
 * or running forever per operator are not settings.
 */
@ConfigurationProperties("app")
public record ScannerSettings(@DefaultValue Scan scan, @DefaultValue Ocr ocr,
                              @DefaultValue InvisibleText invisibleText, @DefaultValue CoveredText coveredText,
                              @DefaultValue Ai ai) {

    /**
     * @param timeLimit            for the whole file until its pages are read and drawn, so for as long as
     *                             it holds a scan slot on the server; zero for no limit
     * @param limitsPerCheck       whether the limits of the single checks apply as well, so a slow check
     *                             cannot starve the rest
     * @param maxPages             pages a document may have
     * @param textTimeLimit        for extracting the page text of the whole document
     * @param imageSearchTimeLimit for finding images across the document, not counting OCR itself
     * @param appearanceTimeLimit  for reading the text annotations draw
     * @param ruleTimeLimit        for matching the wording rules, after the pages are read; zero for no limit
     * @param previews             whether flagged pages are drawn for the web app's report
     */
    public record Scan(@DefaultValue("60s") Duration timeLimit,
                       @DefaultValue("true") boolean limitsPerCheck,
                       @DefaultValue("50") int maxPages,
                       @DefaultValue("15s") Duration textTimeLimit,
                       @DefaultValue("10s") Duration imageSearchTimeLimit,
                       @DefaultValue("10s") Duration appearanceTimeLimit,
                       @DefaultValue("20s") Duration ruleTimeLimit,
                       @DefaultValue("true") boolean previews) {}

    /**
     * OCR reads images in document order until this time is spent or this many
     * are read, whichever comes first. A fixed cap of the first 10 images on the
     * first 5 pages left most real papers Inconclusive: a figure is often made of
     * dozens of images, and the 11th was never read.
     */
    public record Ocr(@DefaultValue("20s") Duration timeLimit, @DefaultValue("400") int maxImages) {}

    /** Time, pages and single-line rereads for comparing invisible text with the drawn page. */
    public record InvisibleText(@DefaultValue("30s") Duration timeLimit, @DefaultValue("10") int maxPages,
                                @DefaultValue("300") int maxLineCrops) {}

    /** Time and pages for drawing pages to see whether text with something over it shows. */
    public record CoveredText(@DefaultValue("15s") Duration timeLimit, @DefaultValue("10") int maxPages) {}

    /**
     * @param dailyLimit    Gemini calls the whole server may make in a day. The key's quota is shared
     *                      by everyone, so without a ceiling below it, one visitor could use it up and
     *                      leave AI analysis unavailable to all others for the rest of the day, or run
     *                      up a bill on a paid key. No limit unless set: the CLI runs on its user's own key.
     * @param maxConcurrent Gemini calls that may be running at once. A scan gives its slot back before
     *                      this layer runs, so nothing else bounds them, and each holds a server thread
     *                      and the finished previews until Gemini answers, up to a minute when it is slow.
     */
    public record Ai(@DefaultValue("0") int dailyLimit, @DefaultValue("4") int maxConcurrent) {
        public Ai {
            if (maxConcurrent < 1) {
                throw new IllegalArgumentException("app.ai.max-concurrent must be at least 1");
            }
        }
    }
}
