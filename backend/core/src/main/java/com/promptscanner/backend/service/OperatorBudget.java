package com.promptscanner.backend.service;

import java.time.Duration;
import java.util.function.BooleanSupplier;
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
     * Pixels in all the pictures being drawn at once, one within another, before
     * they reach the page: four pages' worth, at 4 bytes each.
     */
    static final long MAX_PIXELS_HELD = 16_000_000;

    /**
     * Thrown when the budget is spent. Deliberately unchecked: PDFBox catches an
     * IOException raised while drawing a form, logs it and carries on, which
     * would swallow the signal and let a page report itself as fully processed.
     */
    static final class Exceeded extends RuntimeException {
        Exceeded() {
            super("content stream budget exceeded");
        }
    }

    /** Glyphs between looks at the clock. */
    private static final int GLYPHS_PER_CHECK = 256;

    /** Colours of a shading between looks at the clock. */
    private static final int COLOURS_PER_CHECK = 64;

    private final int maxOperatorsPerPage;
    private final long timeLimitNanos;
    private final LongSupplier clock;
    private final BooleanSupplier fileOutOfTime;
    private long startedAt;
    private int operators;
    private long pixelsHeld;
    private int glyphs;
    private int colours;

    /** The clock starts now. */
    OperatorBudget(Duration timeLimit) {
        this(timeLimit, () -> false);
    }

    /** @param fileOutOfTime ends the budget whatever is left of it, and whatever was excluded from it */
    OperatorBudget(Duration timeLimit, BooleanSupplier fileOutOfTime) {
        this(MAX_OPERATORS_PER_PAGE, timeLimit, System::nanoTime, fileOutOfTime);
    }

    OperatorBudget(int maxOperatorsPerPage, Duration timeLimit, LongSupplier clock) {
        this(maxOperatorsPerPage, timeLimit, clock, () -> false);
    }

    private OperatorBudget(int maxOperatorsPerPage, Duration timeLimit, LongSupplier clock,
                           BooleanSupplier fileOutOfTime) {
        this.maxOperatorsPerPage = maxOperatorsPerPage;
        this.timeLimitNanos = timeLimit.toNanos();
        this.clock = clock;
        this.fileOutOfTime = fileOutOfTime;
        this.startedAt = clock.getAsLong();
    }

    /** Resets the per-page count. Time already spent stays spent. */
    void startPage() {
        operators = 0;
        pixelsHeld = 0;
    }

    /** Accounts for a picture kept in memory until {@link #release} is called with the same size. */
    void hold(long pixels) {
        pixelsHeld += pixels;
        if (pixelsHeld > MAX_PIXELS_HELD) {
            throw new Exceeded();
        }
    }

    void release(long pixels) {
        pixelsHeld -= pixels;
    }

    /** Accounts for one operator. */
    void charge() {
        if (++operators > maxOperatorsPerPage || isOutOfTime()) {
            throw new Exceeded();
        }
    }

    /**
     * Accounts for one glyph. A single operator can show any number of them, so
     * looking at the clock between operators alone let one run far past the limit.
     */
    void chargeGlyph() {
        if (++glyphs % GLYPHS_PER_CHECK == 0 && isOutOfTime()) {
            throw new Exceeded();
        }
    }

    /** Accounts for one colour of a shading, as one operator can paint a page full of them. */
    void chargeColour() {
        if (++colours % COLOURS_PER_CHECK == 0 && isOutOfTime()) {
            throw new Exceeded();
        }
    }

    boolean isOutOfTime() {
        return clock.getAsLong() - startedAt >= timeLimitNanos || fileOutOfTime.getAsBoolean();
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
