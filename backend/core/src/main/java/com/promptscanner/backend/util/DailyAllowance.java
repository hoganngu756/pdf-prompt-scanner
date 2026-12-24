package com.promptscanner.backend.util;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;

/**
 * A number of uses per key per day, all renewed at midnight Pacific time,
 * when Google renews the Gemini API's daily quota.
 *
 * Bounded memory: past {@code maxKeys} keys in one day, a key not yet seen is
 * refused rather than tracked. Only a flood of distinct clients reaches that,
 * and turning new ones away is the outcome the allowance exists for.
 */
public final class DailyAllowance {

    private static final ZoneId QUOTA_ZONE = ZoneId.of("America/Los_Angeles");

    private final int perKey;
    private final int maxKeys;
    private final Clock clock;
    private final Map<String, Integer> used = new HashMap<>();
    private LocalDate day;

    /** @param perKey uses per key per day; 0 or less for no limit */
    public DailyAllowance(int perKey, int maxKeys, Clock clock) {
        this.perKey = perKey;
        this.maxKeys = maxKeys;
        this.clock = clock;
    }

    public static DailyAllowance unlimited() {
        return new DailyAllowance(0, 0, Clock.systemUTC());
    }

    /** Spends one use for {@code key}; false, spending nothing, if none is left today. */
    public synchronized boolean tryTake(String key) {
        if (perKey <= 0) {
            return true;
        }
        LocalDate today = LocalDate.now(clock.withZone(QUOTA_ZONE));
        if (!today.equals(day)) {
            day = today;
            used.clear();
        }
        Integer count = used.get(key);
        if (count == null) {
            if (used.size() >= maxKeys) {
                return false;
            }
            count = 0;
        }
        if (count >= perKey) {
            return false;
        }
        used.put(key, count + 1);
        return true;
    }
}
