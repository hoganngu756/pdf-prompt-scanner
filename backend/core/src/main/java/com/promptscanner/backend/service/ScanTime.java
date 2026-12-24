package com.promptscanner.backend.service;

import java.time.Duration;
import java.time.Instant;

/**
 * How long each slow check of one file may run.
 *
 * The server gives each check its own limit, so one slow check cannot starve
 * the next. The command-line tool gives the whole file one deadline that the
 * checks share, which is what a user asking for a time limit means; or none.
 */
final class ScanTime {

    /** Long enough to never matter, short enough that no clock arithmetic overflows. */
    static final Duration UNLIMITED = Duration.ofDays(3650);

    /** Null when each check keeps its own limit. */
    private final Instant deadline;

    private ScanTime(Instant deadline) {
        this.deadline = deadline;
    }

    static ScanTime perCheck() {
        return new ScanTime(null);
    }

    /** @param total for the whole file, from now; zero for no limit */
    static ScanTime shared(Duration total) {
        return new ScanTime(Instant.now().plus(total.isZero() ? UNLIMITED : total));
    }

    boolean isShared() {
        return deadline != null;
    }

    /** The time a check starting now may take: its own limit, or what is left of the file's. */
    Duration forCheck(Duration ownLimit) {
        if (deadline == null) {
            return ownLimit;
        }
        Duration left = Duration.between(Instant.now(), deadline);
        return left.isNegative() ? Duration.ZERO : left;
    }
}
