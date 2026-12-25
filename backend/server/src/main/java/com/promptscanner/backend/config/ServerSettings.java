package com.promptscanner.backend.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;

/** The web server's own settings, under {@code app} beside the engine's {@link ScannerSettings}. */
@ConfigurationProperties("app")
public record ServerSettings(@DefaultValue Scan scan, @DefaultValue Api api, @DefaultValue Ai ai,
                             @DefaultValue Cors cors) {

    /**
     * @param maxConcurrent     scans running at once
     * @param maxWaiting        scans that may wait in line for one to finish
     * @param maxWait           how long each of them waits
     * @param rateLimitRpm      scans a minute for each client. Scans are expensive (render + OCR + LLM),
     *                          so they get a tight budget.
     * @param trustedProxyCount hops added by proxies in front of this app: 1 for a single Render/CDN layer,
     *                          0 when the app is reached directly (local dev). Entries left of this depth
     *                          are client-supplied and are never trusted. Getting this wrong in the "too
     *                          high" direction is what makes X-Forwarded-For spoofable, so it is explicit.
     */
    public record Scan(@DefaultValue("2") int maxConcurrent, @DefaultValue("10") int maxWaiting,
                       @DefaultValue("30s") Duration maxWait, @DefaultValue("10") int rateLimitRpm,
                       @DefaultValue("1") int trustedProxyCount) {
        public Scan {
            if (maxConcurrent < 1) {
                throw new IllegalArgumentException("app.scan.max-concurrent must be at least 1");
            }
            if (maxWaiting < 0) {
                throw new IllegalArgumentException("app.scan.max-waiting must not be negative");
            }
        }
    }

    /**
     * @param rateLimitRpm cheap reads share a separate, roomier budget -- browsing the
     *                     tabs issues several requests and must not burn the scan allowance
     */
    public record Api(@DefaultValue("120") int rateLimitRpm) {}

    /** @param perClientDailyLimit AI analyses each address may ask for in a day; 0 for no limit */
    public record Ai(@DefaultValue("0") int perClientDailyLimit) {}

    /** @param allowedOrigins sites allowed to call the API; there is no safe default */
    public record Cors(List<String> allowedOrigins) {
        public Cors {
            if (allowedOrigins == null) {
                throw new IllegalArgumentException("app.cors.allowed-origins must be set");
            }
        }
    }
}
