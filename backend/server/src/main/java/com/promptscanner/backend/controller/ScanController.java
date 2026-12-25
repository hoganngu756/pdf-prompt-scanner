package com.promptscanner.backend.controller;

import com.promptscanner.backend.dto.ScanResponse;
import com.promptscanner.backend.error.RequestRefusedException;
import com.promptscanner.backend.interceptor.IpRateLimitingInterceptor;
import com.promptscanner.backend.service.ScanOrchestrationService;
import com.promptscanner.backend.util.DailyAllowance;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.Duration;
import java.util.Locale;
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
     * Places in line for a slot. Each one holds a server thread and an upload on
     * disk while it waits, so a burst from many addresses is turned away once
     * the line is full rather than taking every thread the server has.
     */
    private final Semaphore waitingPlaces;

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

    private static final Duration RETRY_SOON = Duration.ofSeconds(10);

    public ScanController(ScanOrchestrationService scanOrchestrationService,
                          @Value("${app.scan.max-concurrent:2}") int maxConcurrent,
                          @Value("${app.scan.max-wait:30s}") Duration maxWait,
                          @Value("${app.scan.max-waiting:10}") int maxWaiting,
                          @Value("${app.ai.per-client-daily-limit:0}") int aiPerClientDailyLimit) {
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("app.scan.max-concurrent must be at least 1");
        }
        if (maxWaiting < 0) {
            throw new IllegalArgumentException("app.scan.max-waiting must not be negative");
        }
        this.scanOrchestrationService = scanOrchestrationService;
        this.scanSlots = new Semaphore(maxConcurrent, true);
        this.maxWait = maxWait;
        this.waitingPlaces = new Semaphore(maxWaiting);
        this.aiPerClient = new DailyAllowance(aiPerClientDailyLimit, MAX_AI_CLIENTS, java.time.Clock.systemUTC());
    }

    @PostMapping("/scan")
    public ResponseEntity<ScanResponse> scanPdf(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "useLLM", defaultValue = "false") boolean useLLM,
            @RequestParam(value = "useHeuristics", defaultValue = "true") boolean useHeuristics,
            HttpServletRequest request
    ) throws InterruptedException, IOException {
        requirePdf(file);

        // Refused at once rather than queued, so one client can't fill the line either
        String client = clientAddress(request);
        if (!clientsScanning.add(client)) {
            throw new RequestRefusedException(HttpStatus.TOO_MANY_REQUESTS,
                    "You already have a scan in progress. Wait for it to finish, then try again.", RETRY_SOON);
        }

        // Waiting is cheap: the upload is still on disk at this point.
        boolean acquired = false;
        try {
            acquired = acquireSlot();
        } finally {
            if (!acquired) {
                clientsScanning.remove(client);
            }
        }
        if (!acquired) {
            throw new RequestRefusedException(HttpStatus.SERVICE_UNAVAILABLE,
                    "The scanner is busy. Please try again in a moment.", RETRY_SOON);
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
        try {
            return ResponseEntity.ok(scanOrchestrationService.orchestrateScan(file.getBytes(),
                    useLLM, useHeuristics, releaseSlot, () -> aiPerClient.tryTake(client)));
        } finally {
            releaseSlot.run();
        }
    }

    /** Takes a scan slot, waiting in line for one if there is a place; false if not. */
    private boolean acquireSlot() throws InterruptedException {
        // With a time, even zero, so that it does not jump ahead of those in line
        if (scanSlots.tryAcquire(0, TimeUnit.MILLISECONDS)) {
            return true;
        }
        if (!waitingPlaces.tryAcquire()) {
            return false;
        }
        try {
            return scanSlots.tryAcquire(maxWait.toMillis(), TimeUnit.MILLISECONDS);
        } finally {
            waitingPlaces.release();
        }
    }

    /** A quick look at what was sent; whether it really is a PDF is known once it is parsed. */
    private static void requirePdf(MultipartFile file) {
        if (file.isEmpty()) {
            throw new RequestRefusedException(HttpStatus.BAD_REQUEST, "File is empty or missing.");
        }
        String name = file.getOriginalFilename();
        if (!"application/pdf".equals(file.getContentType())
                || name == null || !name.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
            throw new RequestRefusedException(HttpStatus.BAD_REQUEST,
                    "Invalid file type. Only PDF files are accepted.");
        }
    }

    /** The address the rate limiter resolved, behind any trusted proxies. */
    private static String clientAddress(HttpServletRequest request) {
        Object resolved = request.getAttribute(IpRateLimitingInterceptor.CLIENT_ADDRESS);
        return resolved instanceof String address ? address : request.getRemoteAddr();
    }
}
