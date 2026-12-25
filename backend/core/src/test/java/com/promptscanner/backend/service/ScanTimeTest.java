package com.promptscanner.backend.service;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScanTimeTest {

    private static ScanTime start(String... settings) {
        return ScanTime.start(TestSettings.with(settings).scan());
    }

    @Test
    void aCheckKeepsItsOwnLimitWhileTheFileHasMoreLeft() {
        assertEquals(Duration.ofSeconds(20), start().forCheck(Duration.ofSeconds(20)));
    }

    @Test
    void aCheckGetsNoMoreThanTheFileHasLeft() {
        Duration left = start("app.scan.time-limit=5s").forCheck(Duration.ofSeconds(20));

        assertTrue(left.compareTo(Duration.ofSeconds(5)) <= 0, left.toString());
    }

    @Test
    void withoutLimitsPerCheckEachGetsAllThatIsLeft() {
        Duration left = start("app.scan.limits-per-check=false").forCheck(Duration.ofSeconds(5));

        assertTrue(left.compareTo(Duration.ofSeconds(55)) > 0 && left.compareTo(Duration.ofSeconds(60)) <= 0,
                "the file's time, not the check's own 5 s: " + left);
    }

    @Test
    void aPassedDeadlineLeavesNothing() throws InterruptedException {
        ScanTime time = start("app.scan.time-limit=1ns");
        Thread.sleep(2);

        assertTrue(time.isOver());
        assertEquals(Duration.ZERO, time.forCheck(Duration.ofSeconds(20)));
    }

    @Test
    void zeroMeansNoLimit() {
        ScanTime time = start("app.scan.limits-per-check=false", "app.scan.time-limit=0s");
        Duration left = time.forCheck(Duration.ofSeconds(20));

        assertFalse(time.isOver());
        assertTrue(left.compareTo(Duration.ofDays(365)) > 0, left.toString());
        // Still within what OperatorBudget and Tesseract's deadline can hold
        assertFalse(new OperatorBudget(left).isOutOfTime());
    }
}
