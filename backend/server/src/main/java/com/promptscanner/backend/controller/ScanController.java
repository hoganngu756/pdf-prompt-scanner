package com.promptscanner.backend.controller;

import com.promptscanner.backend.dto.ScanResponse;
import com.promptscanner.backend.service.ScanLimitException;
import com.promptscanner.backend.service.ScanOrchestrationService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@RestController
@RequestMapping("/api")
public class ScanController {

    private final ScanOrchestrationService scanOrchestrationService;

    /**
     * A scan holds the parsed document and its rendered pages in memory, so the
     * number running at once has to be bounded or a burst exhausts the heap. The
     * per-IP rate limit does not do that: it says nothing about many clients.
     */
    private final Semaphore scanSlots;
    private final Duration maxWait;

    public ScanController(ScanOrchestrationService scanOrchestrationService,
                          @Value("${app.scan.max-concurrent:2}") int maxConcurrent,
                          @Value("${app.scan.max-wait:30s}") Duration maxWait) {
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("app.scan.max-concurrent must be at least 1");
        }
        this.scanOrchestrationService = scanOrchestrationService;
        this.scanSlots = new Semaphore(maxConcurrent, true);
        this.maxWait = maxWait;
    }

    @PostMapping("/scan")
    public ResponseEntity<ScanResponse> scanPdf(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "useLLM", defaultValue = "false") boolean useLLM,
            @RequestParam(value = "useHeuristics", defaultValue = "true") boolean useHeuristics
    ) throws InterruptedException {
        ScanResponse response = new ScanResponse();

        if (file.isEmpty()) {
            response.setError("File is empty or missing.");
            return ResponseEntity.badRequest().body(response);
        }

        // Security: Validate file type
        String contentType = file.getContentType();
        String originalName = file.getOriginalFilename();
        if (contentType == null || !contentType.equals("application/pdf") ||
            originalName == null || !originalName.toLowerCase().endsWith(".pdf")) {
            response.setError("Invalid file type. Only PDF files are accepted.");
            return ResponseEntity.badRequest().body(response);
        }

        // Waiting is cheap: the upload is still on disk at this point.
        if (!scanSlots.tryAcquire(maxWait.toMillis(), TimeUnit.MILLISECONDS)) {
            response.setError("The scanner is busy. Please try again in a moment.");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header(HttpHeaders.RETRY_AFTER, "10")
                    .body(response);
        }

        // The slot protects memory, and the parsed document is gone once extraction
        // ends. Holding it through the AI call (up to a minute) would let a few slow
        // answers block every other scan, so it is given back at that point.
        AtomicBoolean slotHeld = new AtomicBoolean(true);
        Runnable releaseSlot = () -> {
            if (slotHeld.getAndSet(false)) {
                scanSlots.release();
            }
        };
        try {
            return ResponseEntity.ok(
                    scanOrchestrationService.orchestrateScan(file.getOriginalFilename(), file.getBytes(),
                            useLLM, useHeuristics, releaseSlot));
        } catch (ScanLimitException e) {
            response.setError(e.getMessage());
            response.setLimitsReached(true);
            return ResponseEntity.badRequest().body(response);
        } catch (IllegalArgumentException e) {
            response.setError(e.getMessage());
            return ResponseEntity.badRequest().body(response);
        } catch (Exception e) {
            throw new RuntimeException("Failed to process the PDF file", e);
        } finally {
            releaseSlot.run();
        }
    }
}
