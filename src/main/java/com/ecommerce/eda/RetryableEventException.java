package com.ecommerce.eda;

/**
 * Signals a transient consumer failure (e.g., temporary downstream timeout or DB deadlock)
 * that should be routed to the non-blocking TTL retry queue up to the configured max retries.
 */
public class RetryableEventException extends RuntimeException {

    public RetryableEventException(final String message) {
        super(message);
    }

    public RetryableEventException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
