package com.promptscanner.backend.service;

/**
 * A file refused for exceeding one of the scan's own limits, such as its page
 * count, rather than for being unreadable. The command-line tool lifts those
 * limits, so the web app can point there.
 */
public class ScanLimitException extends UnscannableFileException {

    public ScanLimitException(String message) {
        super(message);
    }
}
