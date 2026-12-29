package com.ecommerce.exception;

/**
 * Thrown when the catalog DB bulkhead is saturated and cannot grant a concurrency permit
 * within its short wait budget. Mapped to HTTP 503 Service Unavailable with {@code Retry-After}.
 */
public class BulkheadFullException extends RuntimeException {

    private final int retryAfterSeconds;

    public BulkheadFullException(final String message, final int retryAfterSeconds) {
        super(message);
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    public int getRetryAfterSeconds() {
        return this.retryAfterSeconds;
    }
}
