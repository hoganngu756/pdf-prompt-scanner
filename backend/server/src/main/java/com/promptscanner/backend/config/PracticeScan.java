package com.promptscanner.backend.config;

import com.promptscanner.backend.service.ScanOrchestrationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/**
 * Scans a small PDF as the server starts, before it takes requests. Off unless
 * app.scan.practice is true.
 *
 * The first scan loads the PDF library's classes, the fonts and the OCR model,
 * which costs several times what the scan itself does, and counts against the time
 * limits of its checks. This does it beforehand, for a server that stays up. It is
 * no use on one that sleeps when idle, where a visitor waits for the start: on
 * Render's free plan it added about 30 seconds to that and took 5 off the scan.
 *
 * The PDF has one of everything that is slow to start: text that is drawn, not
 * drawn, covered, and in the colour of the page, pictures of words, and a note.
 */
@Component
@ConditionalOnProperty(name = "app.scan.practice")
class PracticeScan implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(PracticeScan.class);

    private final ScanOrchestrationService scans;

    PracticeScan(ScanOrchestrationService scans) {
        this.scans = scans;
    }

    /** Called before the web server opens its port. */
    @Override
    public void afterSingletonsInstantiated() {
        long start = System.nanoTime();
        try {
            log.info("Practice scan of a built-in PDF, which has hidden text to find");
            // Without the AI layer, which has a daily quota
            scans.orchestrateScan(new ClassPathResource("practice-scan.pdf").getContentAsByteArray(), false, true);
            log.info("Practice scan done in {} ms", (System.nanoTime() - start) / 1_000_000);
        } catch (Exception | LinkageError e) {
            // Only a head start: the server works without it
            log.warn("The practice scan failed, so the first scan will be slow", e);
        }
    }
}
