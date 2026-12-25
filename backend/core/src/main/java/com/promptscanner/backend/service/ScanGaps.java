package com.promptscanner.backend.service;

import java.util.ArrayList;
import java.util.List;

/** What one scan could not examine, gathered as its checks run. */
final class ScanGaps {

    private final List<String> limitations = new ArrayList<>();
    private boolean limitsReached;

    void add(String limitation) {
        limitations.add(limitation);
    }

    void addAll(List<String> more) {
        limitations.addAll(more);
    }

    /** A gap left by a time or count limit, which the command-line tool lifts. */
    void addFromLimit(String limitation) {
        limitsReached = true;
        limitations.add(limitation);
    }

    List<String> limitations() {
        return limitations;
    }

    boolean limitsReached() {
        return limitsReached;
    }
}
