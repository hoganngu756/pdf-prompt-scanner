package com.promptscanner.backend.service;

import com.promptscanner.backend.config.ScannerSettings;

import java.time.Duration;
import java.time.Instant;

/**
 * How long one file's scan, and each slow check within it, may run.
 *
 * The whole file has one deadline. On the server each check also has its own
 * limit, so one slow check cannot starve the next. The command-line tool drops
 * those: the deadline alone is what a user asking for a time limit means.
 */
final class ScanTime {

    /** Long enough to never matter, short enough that no clock arithmetic overflows. */
    static final Duration UNLIMITED = Duration.ofDays(3650);

    private final Instant deadline;
    private final boolean limitsPerCheck;

    private ScanTime(Instant deadline, boolean limitsPerCheck) {
        this.deadline = deadline;
        this.limitsPerCheck = limitsPerCheck;
    }

    /** The clock starts now. */
    static ScanTime start(ScannerSettings.Scan settings) {
        return new ScanTime(Instant.now().plus(orUnlimited(settings.timeLimit())), settings.limitsPerCheck());
    }

    /** A limit where zero stands for none. */
    static Duration orUnlimited(Duration limit) {
        return limit.isZero() ? UNLIMITED : limit;
    }

    /** The time a check starting now may take: what is left of the file's, or its own limit if that is less. */
    Duration forCheck(Duration ownLimit) {
        Duration left = Duration.between(Instant.now(), deadline);
        if (left.isNegative()) {
            return Duration.ZERO;
        }
        return limitsPerCheck && ownLimit.compareTo(left) < 0 ? ownLimit : left;
    }

    boolean isOver() {
        return !Instant.now().isBefore(deadline);
    }
}
