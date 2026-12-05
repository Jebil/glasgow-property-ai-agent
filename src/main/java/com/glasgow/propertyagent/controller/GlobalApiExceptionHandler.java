package com.glasgow.propertyagent.controller;

import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/**
 * Global REST exception handler converting validation failures, invalid arguments,
 * oversized uploads, and unexpected errors into safe structured JSON responses (B4-11).
 */
@RestControllerAdvice
public class GlobalApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalApiExceptionHandler.class);

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidation(MethodArgumentNotValidException ex) {
        List<String> details = ex.getBindingResult().getFieldErrors().stream()
            .map(err -> err.getField() + ": " + err.getDefaultMessage())
            .toList();
        return ResponseEntity.badRequest().body(Map.of(
            "error", "Validation failed",
            "details", details
        ));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<Map<String, Object>> handleConstraintViolation(ConstraintViolationException ex) {
        List<String> details = ex.getConstraintViolations().stream()
            .map(v -> v.getPropertyPath() + ": " + v.getMessage())
            .toList();
        return ResponseEntity.badRequest().body(Map.of(
            "error", "Validation failed",
            "details", details
        ));
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<Map<String, Object>> handleBadRequest(Exception ex) {
        String msg = (ex instanceof IllegalArgumentException && ex.getMessage() != null && !ex.getMessage().isBlank())
            ? ex.getMessage()
            : "Malformed request payload";
        return ResponseEntity.badRequest().body(Map.of("error", msg));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, Object>> handleUploadTooLarge(MaxUploadSizeExceededException ex) {
        return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).body(Map.of(
            "error", "Uploaded file exceeds the 20 MB maximum size limit."
        ));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handleResponseStatus(ResponseStatusException ex) {
        String msg = ex.getReason() != null ? ex.getReason() : ex.getStatusCode().toString();
        return ResponseEntity.status(ex.getStatusCode()).body(Map.of("error", msg));
    }

    @ExceptionHandler({AsyncRequestNotUsableException.class, AsyncRequestTimeoutException.class})
    public ResponseEntity<Void> handleAsyncClientDisconnect(Exception ex) {
        log.debug("Async/SSE request closed or timed out: {}", ex.getMessage());
        return null;
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnexpected(Exception ex) {
        if (isClientAbort(ex)) {
            log.debug("Client aborted connection before response completed: {}", ex.getMessage());
            return null;
        }
        // Standard Spring MVC exceptions (404 no resource, 405, 415, missing params, type mismatch) implement
        // ErrorResponse and carry their own status; never report them as 500 / ERROR stack traces.
        if (ex instanceof org.springframework.web.ErrorResponse er) {
            int code = er.getStatusCode().value();
            log.debug("REST request rejected with HTTP {}: {}", code, ex.getMessage());
            HttpStatus resolved = HttpStatus.resolve(code);
            String msg = code == 404 ? "Not found"
                : (code == 405 ? "Method not allowed"
                : (resolved != null ? resolved.getReasonPhrase() : "Request rejected"));
            return ResponseEntity.status(er.getStatusCode()).body(Map.of("error", msg));
        }
        if (ex instanceof org.springframework.web.method.annotation.MethodArgumentTypeMismatchException) {
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid request parameter"));
        }
        log.error("Unhandled REST controller exception: {}", ex.getMessage(), ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
            "error", "Internal server error"
        ));
    }

    private static boolean isClientAbort(Throwable ex) {
        Throwable cur = ex;
        for (int depth = 0; cur != null && depth < 12; depth++) {
            String simpleName = cur.getClass().getSimpleName();
            if ("ClientAbortException".equals(simpleName) || "AsyncRequestNotUsableException".equals(simpleName)) {
                return true;
            }
            if (cur instanceof java.io.IOException && cur.getMessage() != null) {
                String lower = cur.getMessage().toLowerCase(java.util.Locale.ROOT);
                if (lower.contains("broken pipe")
                        || lower.contains("connection reset")
                        || lower.contains("connection was aborted")
                        || lower.contains("forcibly closed")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }
}
