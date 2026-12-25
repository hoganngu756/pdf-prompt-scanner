package com.promptscanner.backend.service;

import java.util.function.BooleanSupplier;

/**
 * Text that stops being readable once time is up, so that a pattern being
 * matched against it stops too. Java offers no other way to interrupt a match,
 * and one rule over a million characters written to slow it down can take seconds.
 */
final class TimedText implements CharSequence {

    /** Thrown out of the match when time is up. */
    static final class OutOfTime extends RuntimeException {
        private OutOfTime() {
            super("time to match text ran out", null, false, false);
        }
    }

    /** Characters read between looks at the clock, which costs far more than reading one. */
    private static final int READS_PER_CHECK = 1 << 14;

    private final String text;
    private final BooleanSupplier outOfTime;
    private int reads;

    /** @throws OutOfTime if time is up already */
    TimedText(String text, BooleanSupplier outOfTime) {
        this.text = text;
        this.outOfTime = outOfTime;
        check();
    }

    private void check() {
        if (outOfTime.getAsBoolean()) {
            throw new OutOfTime();
        }
    }

    @Override
    public char charAt(int index) {
        if (++reads == READS_PER_CHECK) {
            reads = 0;
            check();
        }
        return text.charAt(index);
    }

    @Override
    public int length() {
        return text.length();
    }

    @Override
    public CharSequence subSequence(int start, int end) {
        return text.subSequence(start, end);
    }

    @Override
    public String toString() {
        return text;
    }
}
