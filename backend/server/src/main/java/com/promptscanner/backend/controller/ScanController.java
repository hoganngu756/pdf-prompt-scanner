package com.promptscanner.backend.controller;

import com.promptscanner.backend.dto.ScanResponse;
import com.promptscanner.backend.interceptor.IpRateLimitingInterceptor;
import com.promptscanner.backend.service.ScanLimitException;
import com.promptscanner.backend.service.ScanOrchestrationService;
import com.promptscanner.backend.service.Verdicts;
import com.promptscanner.backend.util.DailyAllowance;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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

    /**
     * Addresses with a scan waiting for or holding a slot. One client sending
     * scans in parallel could otherwise take every slot, and every place in
     * line, and so lock everyone else out until the rate limit ran out. Bounded
     * by the number of requests in flight, so it needs no eviction.
     */
    private final Set<String> clientsScanning = ConcurrentHashMap.newKeySet();

    /**
     * AI analyses each address may ask for in a day. The server-wide daily limit
     * keeps the Gemini quota from running out; this keeps one visitor from
     * spending all of it, so the others still get AI analysis that day.
     */
    private final DailyAllowance aiPerClient;

    /** Ceiling on addresses tracked in a day, so the map can't grow without bound. */
    private static final int MAX_AI_CLIENTS = 100_000;

    static final String AI_ALLOWANCE_USED =
            "You have used today's AI analyses, so this layer did not run. The other checks still ran. "
                    + "AI analysis is available again after midnight Pacific time.";

    public ScanController(ScanOrchestrationService scanOrchestrationService,
                          @Value("${app.scan.max-concurrent:2}") int maxConcurrent,
                          @Value("${app.scan.max-wait:30s}") Duration maxWait,
                          @Value("${app.ai.per-client-daily-limit:0}") int aiPerClientDailyLimit) {
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("app.scan.max-concurrent must be at least 1");
        }
        this.scanOrchestrationService = scanOrchestrationService;
        this.scanSlots = new Semaphore(maxConcurrent, true);
        this.maxWait = maxWait;
        this.aiPerClient = new DailyAllowance(aiPerClientDailyLimit, MAX_AI_CLIENTS, java.time.Clock.systemUTC());
    }

    @PostMapping("/scan")
    public ResponseEntity<ScanResponse> scanPdf(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "useLLM", defaultValue = "false") boolean useLLM,
            @RequestParam(value = "useHeuristics", defaultValue = "true") boolean useHeuristics,
            HttpServletRequest request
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

        // Refused at once rather than queued, so one client can't fill the line either
        String client = clientAddress(request);
        if (!clientsScanning.add(client)) {
            response.setError("You already have a scan in progress. Wait for it to finish, then try again.");
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.RETRY_AFTER, "10")
                    .body(response);
        }

        // Waiting is cheap: the upload is still on disk at this point.
        boolean acquired = false;
        try {
            acquired = scanSlots.tryAcquire(maxWait.toMillis(), TimeUnit.MILLISECONDS);
        } finally {
            if (!acquired) {
                clientsScanning.remove(client);
            }
        }
        if (!acquired) {
            response.setError("The scanner is busy. Please try again in a moment.");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header(HttpHeaders.RETRY_AFTER, "10")
                    .body(response);
        }

        // The slot protects memory, and the parsed document is gone once extraction
        // ends. Holding it through the AI call (up to a minute) would let a few slow
        // answers block every other scan, so it is given back at that point, and
        // the client may start another scan from then on.
        AtomicBoolean slotHeld = new AtomicBoolean(true);
        Runnable releaseSlot = () -> {
            if (slotHeld.getAndSet(false)) {
                clientsScanning.remove(client);
                scanSlots.release();
            }
        };
        // Spent only once the scan is sure to run, so a refused request costs nothing
        boolean aiRefused = useLLM && !aiPerClient.tryTake(client);
        try {
            ScanResponse result = scanOrchestrationService.orchestrateScan(file.getBytes(),
                    useLLM && !aiRefused, useHeuristics, releaseSlot);
            if (aiRefused) {
                result.setLlmResult(ScanResponse.LlmResult.unavailable(AI_ALLOWANCE_USED));
                result.setVerdict(Verdicts.decide(result));
            }
            return ResponseEntity.ok(result);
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

    /** The address the rate limiter resolved, behind any trusted proxies. */
    private static String clientAddress(HttpServletRequest request) {
        Object resolved = request.getAttribute(IpRateLimitingInterceptor.CLIENT_ADDRESS);
        return resolved instanceof String address ? address : request.getRemoteAddr();
    }
}
