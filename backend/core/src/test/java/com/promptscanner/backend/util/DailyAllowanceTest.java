package com.promptscanner.backend.util;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

class DailyAllowanceTest {

    /** A clock that can be moved forward. */
    private static final class MovableClock extends Clock {
        Instant now;

        MovableClock(String instant) {
            now = Instant.parse(instant);
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }

    @Test
    void givesEachKeyItsOwnAllowance() {
        DailyAllowance allowance = new DailyAllowance(2, 10, Clock.systemUTC());

        assertTrue(allowance.tryTake("a"));
        assertTrue(allowance.tryTake("a"));
        assertFalse(allowance.tryTake("a"));
        assertTrue(allowance.tryTake("b"));
    }

    @Test
    void renewsAtMidnightPacificNotUtc() {
        // 07:30 UTC is still the previous day in California (23:30 PST)
        MovableClock clock = new MovableClock("2026-01-15T07:30:00Z");
        DailyAllowance allowance = new DailyAllowance(1, 10, clock);
        assertTrue(allowance.tryTake("a"));

        clock.now = Instant.parse("2026-01-15T07:59:00Z");
        assertFalse(allowance.tryTake("a"), "still the same Pacific day");

        clock.now = Instant.parse("2026-01-15T08:01:00Z");
        assertTrue(allowance.tryTake("a"), "past midnight Pacific");
    }

    @Test
    void refusesNewKeysOnceItTracksAsManyAsItMay() {
        DailyAllowance allowance = new DailyAllowance(5, 2, Clock.systemUTC());
        assertTrue(allowance.tryTake("a"));
        assertTrue(allowance.tryTake("b"));

        assertFalse(allowance.tryTake("c"));
        assertTrue(allowance.tryTake("a"), "keys already tracked keep their allowance");
    }

    @Test
    void zeroMeansNoLimit() {
        DailyAllowance allowance = new DailyAllowance(0, 0, Clock.systemUTC());
        for (int i = 0; i < 1_000; i++) {
            assertTrue(allowance.tryTake("k" + i));
        }
    }
}
