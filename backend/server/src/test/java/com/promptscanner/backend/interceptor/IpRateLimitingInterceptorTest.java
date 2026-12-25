package com.promptscanner.backend.interceptor;

import com.promptscanner.backend.config.ServerSettings;
import com.promptscanner.backend.error.RequestRefusedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class IpRateLimitingInterceptorTest {

    private static final int SCAN_LIMIT = 3;
    /** Mirrors MAX_TRACKED_CLIENTS in the interceptor. */
    private static final int MAX_TRACKED_CLIENTS = 50_000;

    private IpRateLimitingInterceptor interceptor;

    @BeforeEach
    void setUp() {
        interceptor = behindProxies(1);
    }

    private static IpRateLimitingInterceptor behindProxies(int count) {
        return new IpRateLimitingInterceptor(new ServerSettings(
                new ServerSettings.Scan(2, 10, Duration.ofSeconds(30), SCAN_LIMIT, count),
                new ServerSettings.Api(120), new ServerSettings.Ai(0), new ServerSettings.Cors(List.of())));
    }

    private boolean request(String method, String uri, String ip) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        req.setRequestURI(uri);
        req.addHeader("X-Forwarded-For", ip);
        try {
            return interceptor.preHandle(req, new MockHttpServletResponse(), new Object());
        } catch (RequestRefusedException e) {
            assertEquals(HttpStatus.TOO_MANY_REQUESTS, e.status());
            assertTrue(e.retryAfter().toSeconds() > 0);
            return false;
        }
    }

    private boolean scan(String ip) throws Exception {
        return request("POST", "/api/scan", ip);
    }

    private boolean read(String ip) throws Exception {
        return request("GET", "/api/rules", ip);
    }

    /** The sweep is throttled to once per 30s, so tests ask for one explicitly. */
    private void allowSweep() {
        ((AtomicLong) ReflectionTestUtils.getField(interceptor, "lastSweepAt")).set(0);
    }

    @Test
    void refusesOnceTheBudgetIsSpent() throws Exception {
        for (int i = 0; i < SCAN_LIMIT; i++) {
            assertTrue(scan("1.2.3.4"), "request " + i + " should be within budget");
        }
        assertFalse(scan("1.2.3.4"));
    }

    /**
     * Spring routes all of these to the scan handler, so all of them must spend
     * the scan budget. Comparing the raw URI to "/api/scan" let each one through
     * on the read budget instead.
     */
    @Test
    void pathVariantsOfTheScanEndpointShareTheScanBudget() throws Exception {
        for (int i = 0; i < SCAN_LIMIT; i++) {
            assertTrue(request("POST", "/api/scan;x=" + i, "1.2.3.4"));
        }
        assertFalse(request("POST", "/api/scan;x=9", "1.2.3.4"));
        assertFalse(request("POST", "/api/scan;jsessionid=abc", "1.2.3.4"));
        assertFalse(request("POST", "/api/scan/", "1.2.3.4"));
        assertFalse(scan("1.2.3.4"));
    }

    @Test
    void budgetsAreSeparatePerClient() throws Exception {
        for (int i = 0; i < SCAN_LIMIT; i++) {
            scan("1.2.3.4");
        }
        assertFalse(scan("1.2.3.4"));
        assertTrue(scan("5.6.7.8"), "one client's spending must not consume another's");
    }

    @Test
    void scanAndReadBudgetsDoNotShare() throws Exception {
        for (int i = 0; i < SCAN_LIMIT; i++) {
            scan("1.2.3.4");
        }
        assertFalse(scan("1.2.3.4"));
        assertTrue(read("1.2.3.4"), "browsing must not be blocked by the scan budget");
    }

    @Test
    void floodingDistinctAddressesDoesNotForgiveActiveSpend() throws Exception {
        // Regression: eviction at the ceiling used to call buckets.clear(), so
        // anyone able to push the map past its limit wiped every counter — their
        // own included — and got their budget back on demand.

        // 1. Fill the map to its ceiling from throwaway addresses.
        for (int i = 0; i < MAX_TRACKED_CLIENTS; i++) {
            read("10." + (i >> 16 & 0xFF) + "." + (i >> 8 & 0xFF) + "." + (i & 0xFF));
        }

        // 2. Spend a real client's scan budget. Its bucket is now the most recently
        //    seen, which is exactly what eviction must never discard.
        for (int i = 0; i < SCAN_LIMIT; i++) {
            scan("203.0.113.9");
        }
        assertFalse(scan("203.0.113.9"), "precondition: the budget is spent");

        // 3. Force the sweep the flood was meant to provoke.
        allowSweep();
        read("198.51.100.1");

        // 4. The spend must survive it.
        assertFalse(scan("203.0.113.9"),
                "a flood of distinct addresses must not restore an exhausted budget");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> buckets() {
        return (Map<String, Object>) ReflectionTestUtils.getField(interceptor, "buckets");
    }

    @Test
    void reclaimsASpentBucketOnceItHasBeenIdleLongEnough() throws Exception {
        // Regression: tokens are only refilled on use, so an idle bucket that had
        // been spent even once still looked partly empty and was never reclaimed.
        scan("1.2.3.4");
        Object bucket = buckets().get("scan|1.2.3.4");
        ReflectionTestUtils.setField(bucket, "lastRefillTime", System.currentTimeMillis() - 11 * 60 * 1000L);

        allowSweep();
        read("5.6.7.8");

        assertFalse(buckets().containsKey("scan|1.2.3.4"));
    }

    @Test
    void keepsARecentlySpentBucket() throws Exception {
        scan("1.2.3.4");

        allowSweep();
        read("5.6.7.8");

        assertTrue(buckets().containsKey("scan|1.2.3.4"));
    }

    @Test
    void ignoresForwardedHeaderWhenNoProxyIsTrusted() throws Exception {
        // With nothing in front of the app, X-Forwarded-For is purely caller-supplied;
        // honouring it would let one client claim unlimited identities.
        interceptor = behindProxies(0);

        for (int i = 0; i < SCAN_LIMIT; i++) {
            scan("1.1.1." + i);
        }
        assertFalse(scan("9.9.9.9"), "all of these are the same client");
    }

    @Test
    void logsAPseudonymRatherThanTheAddressOfAClientOverTheLimit() throws Exception {
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(IpRateLimitingInterceptor.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logs =
                new ch.qos.logback.core.read.ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            for (String ip : new String[] {"203.0.113.7", "198.51.100.4"}) {
                for (int i = 0; i < SCAN_LIMIT + 2; i++) {
                    scan(ip);
                }
            }
        } finally {
            logger.detachAppender(logs);
        }

        java.util.List<String> lines = logs.list.stream()
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList();
        assertEquals(4, lines.size(), lines.toString());
        lines.forEach(line -> {
            assertFalse(line.contains("203.0.113") || line.contains("198.51.100"), line);
            assertTrue(line.contains("client "), line);
        });
        // The same client keeps the same pseudonym, so repeated abuse still stands out
        assertEquals(pseudonymIn(lines.get(0)), pseudonymIn(lines.get(1)));
        assertNotEquals(pseudonymIn(lines.get(0)), pseudonymIn(lines.get(2)));
    }

    private static String pseudonymIn(String line) {
        return line.replaceAll(".*client (\\S+).*", "$1");
    }
}
