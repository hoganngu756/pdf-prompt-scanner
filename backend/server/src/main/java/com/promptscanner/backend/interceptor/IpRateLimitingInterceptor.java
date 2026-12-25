package com.promptscanner.backend.interceptor;

import com.promptscanner.backend.error.RequestRefusedException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.time.Duration;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class IpRateLimitingInterceptor implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(IpRateLimitingInterceptor.class);

    /**
     * Request attribute holding the client's address as resolved here, so the
     * scan endpoint limits each client by the same address the rate limit uses.
     */
    public static final String CLIENT_ADDRESS = IpRateLimitingInterceptor.class.getName() + ".clientAddress";

    /** Scans are expensive (render + OCR + LLM), so they get a tight budget. */
    @Value("${app.scan.rate-limit-rpm:10}")
    private int rateLimitRpm;

    /**
     * Cheap reads share a separate, roomier budget -- browsing the
     * tabs issues several requests and must not burn the scan allowance.
     */
    @Value("${app.api.rate-limit-rpm:120}")
    private int apiRateLimitRpm;

    /**
     * Hops added by proxies in front of this app: 1 for a single Render/CDN layer,
     * 0 when the app is reached directly (local dev). Entries left of this depth
     * are client-supplied and are never trusted. Getting this wrong in the "too
     * high" direction is what makes X-Forwarded-For spoofable, so it is explicit.
     */
    @Value("${app.scan.trusted-proxy-count:1}")
    private int trustedProxyCount;

    /** Drop a bucket once it has been full and idle for this long. */
    private static final long BUCKET_TTL_MS = 10 * 60 * 1000L;
    private static final int MAX_TRACKED_CLIENTS = 50_000;

    /** Once over the ceiling, evict down to this so the sweep isn't re-triggered at once. */
    private static final int EVICT_DOWN_TO = 40_000;

    /**
     * Sweeping is O(n) over the bucket map, so it must not run per request -- that
     * turns a flood of distinct addresses into quadratic work on the very path
     * that is supposed to shed load.
     */
    private static final long SWEEP_INTERVAL_MS = 30_000L;

    private final AtomicLong lastSweepAt = new AtomicLong(0);

    private final Map<String, TokenBucket> buckets = new ConcurrentHashMap<>();

    /**
     * Keys the pseudonym logged in place of an address. A plain hash would be
     * no protection: every IPv4 address can be hashed in minutes. With a key
     * that is never stored, a pseudonym can't be traced back, and since it
     * changes on every restart, logs from different runs can't be linked either.
     */
    private final javax.crypto.Mac pseudonymKey = newPseudonymKey();

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }

        // Decided by method alone, never by comparing the request path. Spring
        // routes "/api/scan;x=1" to the scan handler, but its raw URI is not
        // equal to "/api/scan", so a path comparison put those requests in the
        // roomy read bucket: 120 scans a minute instead of 10. Scanning is the
        // only POST this API has, and any POST added later gets the tight
        // budget until someone decides otherwise, which is the safe default.
        boolean isScan = "POST".equalsIgnoreCase(request.getMethod());
        int limit = isScan ? rateLimitRpm : apiRateLimitRpm;

        String ip = getClientIp(request);
        request.setAttribute(CLIENT_ADDRESS, ip);
        evictStaleBuckets();
        // Separate buckets so browsing can't consume the scan allowance, or vice versa
        String bucketKey = (isScan ? "scan|" : "api|") + ip;
        TokenBucket bucket = buckets.computeIfAbsent(bucketKey, k -> new TokenBucket(limit, 60000)); // 60s window

        if (!bucket.tryConsume()) {
            log.warn("Rate limit exceeded for client {} on {} requests", pseudonym(ip), isScan ? "scan" : "read");
            throw new RequestRefusedException(HttpStatus.TOO_MANY_REQUESTS, isScan
                    ? "Too many scan requests. Please wait before scanning again."
                    : "Too many requests. Please wait a moment.",
                    // The time one more request takes to earn, rounded up
                    Duration.ofSeconds(limit > 0 ? (60 + limit - 1) / limit : 60));
        }

        return true;
    }

    /**
     * Reads the client address from the right end of X-Forwarded-For.
     *
     * Proxies append, so the rightmost entries are the trustworthy ones; taking
     * the leftmost lets a caller spoof an unlimited number of identities simply by
     * sending their own X-Forwarded-For header, bypassing the limit entirely.
     */
    private String getClientIp(HttpServletRequest request) {
        // With no proxy in front, X-Forwarded-For is purely attacker-controlled and
        // must be ignored outright -- otherwise a direct-exposure deployment is
        // trivially bypassable.
        if (trustedProxyCount <= 0) {
            return request.getRemoteAddr();
        }

        String xfHeader = request.getHeader("X-Forwarded-For");
        if (xfHeader == null || xfHeader.isBlank()) {
            return request.getRemoteAddr();
        }

        String[] hops = xfHeader.split(",");
        // Proxies append, so the rightmost entries are the trustworthy ones. Step
        // back over our own trusted layers to reach the address they observed;
        // anything further left was supplied by the caller and is ignored.
        int index = hops.length - trustedProxyCount;
        if (index < 0) {
            index = 0;
        }
        String candidate = hops[index].trim();
        return candidate.isEmpty() ? request.getRemoteAddr() : candidate;
    }

    private static javax.crypto.Mac newPseudonymKey() {
        try {
            byte[] key = new byte[32];
            new java.security.SecureRandom().nextBytes(key);
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
            return mac;
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is unavailable", e);
        }
    }

    /** A short stand-in for an address, the same for one client throughout this run. */
    private String pseudonym(String address) {
        byte[] digest;
        // A Mac is not thread-safe, and this runs only for refused requests
        synchronized (pseudonymKey) {
            digest = pseudonymKey.doFinal(address.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return java.util.HexFormat.of().formatHex(digest, 0, 4);
    }

    /**
     * Without eviction the map grows once per distinct client address forever,
     * which is itself a memory-exhaustion vector.
     *
     * What this must never do is drop buckets that still hold spent tokens. An
     * earlier version called clear() at the ceiling, which made the limiter
     * self-defeating: flooding the map with distinct source addresses wiped every
     * counter, so an attacker could reset their own budget on demand and cost
     * everyone else their protection at the same time.
     */
    private void evictStaleBuckets() {
        long now = System.currentTimeMillis();
        long last = lastSweepAt.get();
        if (now - last < SWEEP_INTERVAL_MS) {
            return;
        }
        // Whoever wins the CAS does this sweep; everyone else carries on serving.
        if (!lastSweepAt.compareAndSet(last, now)) {
            return;
        }

        // Idle means fully refilled and untouched, so forgetting these changes
        // nobody's effective limit.
        buckets.values().removeIf(b -> b.isIdleSince(now, BUCKET_TTL_MS));

        int size = buckets.size();
        if (size < MAX_TRACKED_CLIENTS) {
            return;
        }

        // Still over the ceiling with nothing idle to reclaim. Drop the least
        // recently seen rather than everything: a flooder's own buckets are the
        // most recently seen, so this is the one policy they cannot use to clear
        // their own record.
        log.warn("Rate limiter tracking {} clients; evicting least-recently-seen down to {}.",
                size, EVICT_DOWN_TO);
        buckets.entrySet().stream()
                .sorted(Comparator.comparingLong(e -> e.getValue().lastSeen()))
                .limit((long) size - EVICT_DOWN_TO)
                .forEach(e -> buckets.remove(e.getKey(), e.getValue()));
    }

    private static class TokenBucket {
        private final double capacity;
        private final long refillIntervalMs;
        private double tokens;
        private long lastRefillTime;

        public TokenBucket(double capacity, long refillIntervalMs) {
            this.capacity = capacity;
            this.refillIntervalMs = refillIntervalMs;
            this.tokens = capacity;
            this.lastRefillTime = System.currentTimeMillis();
        }

        public synchronized boolean tryConsume() {
            refill();
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }

        synchronized long lastSeen() {
            return lastRefillTime;
        }

        /**
         * Idle means untouched for the TTL and fully refilled by now, so forgetting
         * it changes nothing. Tokens are only topped up inside tryConsume(), so the
         * stored count is stale for an idle bucket; the refill it would have
         * received is projected here instead, or any bucket spent even once would
         * never be reclaimed.
         */
        synchronized boolean isIdleSince(long now, long ttlMs) {
            long elapsed = now - lastRefillTime;
            double projected = Math.min(capacity, tokens + (elapsed * capacity) / refillIntervalMs);
            return elapsed > ttlMs && projected >= capacity;
        }

        private void refill() {
            long now = System.currentTimeMillis();
            long duration = now - lastRefillTime;
            if (duration > 0) {
                double tokensToAdd = (duration * capacity) / refillIntervalMs;
                tokens = Math.min(capacity, tokens + tokensToAdd);
                lastRefillTime = now;
            }
        }
    }
}
