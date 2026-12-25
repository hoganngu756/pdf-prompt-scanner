package com.promptscanner.backend.error;

import org.springframework.http.HttpStatus;

import java.time.Duration;

/** A request turned away before its file is scanned. The message is shown to the user. */
public class RequestRefusedException extends RuntimeException {

    private final HttpStatus status;
    private final Duration retryAfter;

    public RequestRefusedException(HttpStatus status, String message) {
        this(status, message, null);
    }

    /** @param retryAfter how long the client should wait before trying again; null if waiting won't help */
    public RequestRefusedException(HttpStatus status, String message, Duration retryAfter) {
        super(message);
        this.status = status;
        this.retryAfter = retryAfter;
    }

    public HttpStatus status() {
        return status;
    }

    public Duration retryAfter() {
        return retryAfter;
    }
}
