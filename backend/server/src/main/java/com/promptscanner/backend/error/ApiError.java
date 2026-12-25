package com.promptscanner.backend.error;

/**
 * The body of every error the API answers with.
 *
 * @param error         what went wrong, in words the web app shows as they are
 * @param limitsReached the file was refused for being over a limit that the
 *                      command-line tool lifts, so the web app can point there
 */
public record ApiError(String error, boolean limitsReached) {}
