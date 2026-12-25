package com.promptscanner.backend.controller;

import com.promptscanner.backend.error.ApiError;
import com.promptscanner.backend.error.RequestRefusedException;
import com.promptscanner.backend.service.ScanLimitException;
import com.promptscanner.backend.service.UnscannableFileException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

/**
 * Turns every failure into an {@link ApiError}, in one place.
 *
 * A request the client got wrong is a 4xx and never an ERROR in the log:
 * anyone can send one, so logging each with a stack trace would let a crawler
 * fill the log and bury the real faults.
 */
@ControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @Value("${spring.servlet.multipart.max-file-size:10MB}")
    private String maxFileSize;

    /** The rate limit, a busy server, or an upload that is plainly not a PDF. */
    @ExceptionHandler(RequestRefusedException.class)
    public ResponseEntity<ApiError> handleRefused(RequestRefusedException ex) {
        HttpHeaders headers = new HttpHeaders();
        if (ex.retryAfter() != null) {
            headers.set(HttpHeaders.RETRY_AFTER, String.valueOf(ex.retryAfter().toSeconds()));
        }
        return answer(ex.status(), headers, ex.getMessage(), false);
    }

    /** Damaged, password-protected, or over the page limit. */
    @ExceptionHandler(UnscannableFileException.class)
    public ResponseEntity<ApiError> handleUnscannable(UnscannableFileException ex) {
        return answer(HttpStatus.BAD_REQUEST, null, ex.getMessage(), ex instanceof ScanLimitException);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiError> handleMaxUploadSizeExceeded(MaxUploadSizeExceededException ex) {
        log.info("Upload rejected: over the configured limit ({})", maxFileSize);
        return answer(HttpStatus.CONTENT_TOO_LARGE, null,
                "File is too large. The maximum upload size is " + maxFileSize + ".", true);
    }

    @ExceptionHandler(MissingServletRequestPartException.class)
    public ResponseEntity<ApiError> handleMissingFile(MissingServletRequestPartException ex) {
        return answer(HttpStatus.BAD_REQUEST, null,
                "No file was sent. Attach a PDF as the \"" + ex.getRequestPartName() + "\" part.", false);
    }

    /** Not multipart at all, or a body that is cut short or has no boundary. */
    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<ApiError> handleBadMultipart(MultipartException ex) {
        // Logged above debug: a server unable to store uploads would end up here too
        log.warn("Upload could not be read: {}", ex.getMessage());
        return answer(HttpStatus.BAD_REQUEST, null,
                "The upload could not be read. Send the PDF as multipart/form-data and try again.", false);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiError> handleBadParameter(MethodArgumentTypeMismatchException ex) {
        return answer(HttpStatus.BAD_REQUEST, null, "The value of \"" + ex.getName() + "\" is not valid.", false);
    }

    /** Everything else: Spring's own refusals keep their status, and the rest is our fault. */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> handleAllExceptions(Exception ex) {
        if (ex instanceof ErrorResponse refusal && refusal.getStatusCode().is4xxClientError()) {
            log.debug("Refused a request: {}", ex.getMessage());
            String message = switch (refusal.getStatusCode().value()) {
                case 404 -> "Not found.";
                case 405 -> "This method is not supported here.";
                case 406 -> "Only JSON responses are available.";
                default -> "The request is not valid.";
            };
            // Such as Allow, which says what a 405 would accept
            return answer(refusal.getStatusCode(), refusal.getHeaders(), message, false);
        }
        log.error("Unhandled exception caught: ", ex);
        // Generic, so no internal details leak
        return answer(HttpStatus.INTERNAL_SERVER_ERROR, null,
                "An unexpected error occurred while processing the request.", false);
    }

    /** Always JSON, whatever the client asked for: it is the only thing this API speaks. */
    private static ResponseEntity<ApiError> answer(HttpStatusCode status, HttpHeaders headers, String message,
                                                   boolean limitsReached) {
        return ResponseEntity.status(status)
                .headers(headers)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ApiError(message, limitsReached));
    }
}
