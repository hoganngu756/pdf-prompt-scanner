package com.promptscanner.backend.service;

/**
 * A file that cannot be scanned through no fault of the scanner: not a PDF,
 * damaged, or password-protected. The message is ours and safe to show, which
 * no other exception's is.
 */
public class UnscannableFileException extends RuntimeException {

    public UnscannableFileException(String message) {
        super(message);
    }
}
