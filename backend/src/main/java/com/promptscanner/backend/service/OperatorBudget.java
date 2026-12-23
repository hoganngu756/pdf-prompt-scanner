package com.promptscanner.backend.service;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * Bounds the content-stream work of one pass over a document.
 *
 * A form XObject can draw another many times over, so the work a page asks for
 * grows exponentially with nesting depth while the file stays tiny: 2.6 KB of
 * forms drawing each other ten times apiece is a billion operators. PDFBox limits
 * how deep forms nest, not how often they are drawn, so every pass that runs a
 * content stream -- text extraction, image enumeration and preview rendering --
 * charges each operator here.
 *
 * Two limits apply: operators per page, and elapsed time for the whole pass. The
 * second is needed because many pages can each stay just within the first, and
 * because one operator can be far more expensive than another.
 *
 * Not thread-safe: use one instance per pass.
 */
final class OperatorBudget {

    static final int MAX_OPERATORS_PER_PAGE = 2_000_000;

    /**
     * Thrown when the budget is spent. Deliberately unchecked: PDFBox catches an
     * IOException raised while drawing a form, logs it and carries on, which
     * would swallow the signal and let a page report itself as fully processed.
     */
    static final class Exceeded extends RuntimeException {
        private Exceeded() {
            super("content stream budget exceeded");
        }
    }

    private final int maxOperatorsPerPage;
    private final long timeLimitNanos;
    private final LongSupplier clock;
    private long startedAt;
    private int operators;

    /** The clock starts now. */
    OperatorBudget(Duration timeLimit) {
        this(MAX_OPERATORS_PER_PAGE, timeLimit, System::nanoTime);
    }

    OperatorBudget(int maxOperatorsPerPage, Duration timeLimit, LongSupplier clock) {
        this.maxOperatorsPerPage = maxOperatorsPerPage;
        this.timeLimitNanos = timeLimit.toNanos();
        this.clock = clock;
        this.startedAt = clock.getAsLong();
    }

    /** Resets the per-page count. Time already spent stays spent. */
    void startPage() {
        operators = 0;
    }

    /** Accounts for one operator. */
    void charge() {
        if (++operators > maxOperatorsPerPage || isOutOfTime()) {
            throw new Exceeded();
        }
    }

    boolean isOutOfTime() {
        return clock.getAsLong() - startedAt >= timeLimitNanos;
    }

    /** Time left before {@link #isOutOfTime()}, never negative. */
    Duration remaining() {
        return Duration.ofNanos(Math.max(0, timeLimitNanos - (clock.getAsLong() - startedAt)));
    }

    /**
     * Runs work that is bounded by its own limits, such as OCR on an image,
     * without counting the time it takes against this budget.
     */
    void excluding(Runnable work) {
        long before = clock.getAsLong();
        try {
            work.run();
        } finally {
            startedAt += clock.getAsLong() - before;
        }
    }
}
