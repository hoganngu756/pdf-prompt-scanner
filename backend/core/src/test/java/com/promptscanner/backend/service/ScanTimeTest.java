package com.promptscanner.backend.service;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScanTimeTest {

    @Test
    void perCheckKeepsEachChecksOwnLimit() {
        ScanTime time = ScanTime.perCheck();

        assertFalse(time.isShared());
        assertEquals(Duration.ofSeconds(20), time.forCheck(Duration.ofSeconds(20)));
    }

    @Test
    void aSharedDeadlineGivesEachCheckWhatIsLeft() {
        ScanTime time = ScanTime.shared(Duration.ofSeconds(60));

        Duration left = time.forCheck(Duration.ofSeconds(5));
        assertTrue(left.compareTo(Duration.ofSeconds(55)) > 0 && left.compareTo(Duration.ofSeconds(60)) <= 0,
                "the file's time, not the check's own 5 s: " + left);
    }

    @Test
    void aPassedDeadlineLeavesNothing() throws InterruptedException {
        ScanTime time = ScanTime.shared(Duration.ofNanos(1));
        Thread.sleep(2);

        assertEquals(Duration.ZERO, time.forCheck(Duration.ofSeconds(20)));
    }

    @Test
    void zeroMeansNoLimit() {
        Duration left = ScanTime.shared(Duration.ZERO).forCheck(Duration.ofSeconds(20));

        assertTrue(left.compareTo(Duration.ofDays(365)) > 0, left.toString());
        // Still within what OperatorBudget and Tesseract's deadline can hold
        new OperatorBudget(left);
    }
}
