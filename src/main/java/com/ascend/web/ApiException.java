package com.ascend.web;

import org.springframework.http.HttpStatus;

/**
 * API error. Plain errors render as {@code {"error": "..."}} (the original shape);
 * errors with a {@code code} render as {@code {"code": "...", "message": "..."}}
 * (plus {@code "email"} when set), which the frontend uses for the
 * email-verification flow.
 */
public class ApiException extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private final String email;
    private final long retryAfterSeconds;

    public ApiException(HttpStatus status, String message) {
        this(status, message, null, null);
    }

    public ApiException(HttpStatus status, String message, String code, String email) {
        this(status, message, code, email, 0);
    }

    public ApiException(HttpStatus status, String message, String code, String email, long retryAfterSeconds) {
        super(message);
        this.status = status;
        this.code = code;
        this.email = email;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public String email() {
        return email;
    }

    /** Seconds for the Retry-After header; 0 means no header. */
    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }

    /** Generic rate-limit error: reveals nothing about which limit was hit. */
    public static ApiException tooManyRequests(long retryAfterSeconds) {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS,
                "Too many attempts. Try again later.", null, null, Math.max(1, retryAfterSeconds));
    }

    public static ApiException badRequest(String msg) {
        return new ApiException(HttpStatus.BAD_REQUEST, msg);
    }

    public static ApiException conflict(String msg) {
        return new ApiException(HttpStatus.CONFLICT, msg);
    }

    public static ApiException notFound(String what) {
        return new ApiException(HttpStatus.NOT_FOUND, what + " not found");
    }
}
