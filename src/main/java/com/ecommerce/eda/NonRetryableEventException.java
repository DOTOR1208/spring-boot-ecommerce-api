package com.ecommerce.eda;

/**
 * Signals a permanent poison-pill consumer failure (e.g., invalid schema or unrecoverable payload)
 * that must be immediately NACKed ({@code requeue=false}) to the dead-letter queue without retrying.
 */
public class NonRetryableEventException extends RuntimeException {

    public NonRetryableEventException(final String message) {
        super(message);
    }

    public NonRetryableEventException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
