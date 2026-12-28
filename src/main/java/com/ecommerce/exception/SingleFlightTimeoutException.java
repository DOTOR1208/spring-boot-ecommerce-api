package com.ecommerce.exception;

/**
 * Thrown when a SingleFlight follower exceeds its wait budget (or is interrupted) while awaiting
 * the in-flight leader's DB load. Mapped to HTTP 503 Service Unavailable so callers retry cleanly
 * without falling back to MySQL under contention.
 */
public class SingleFlightTimeoutException extends RuntimeException {

    public SingleFlightTimeoutException(final String message) {
        super(message);
    }
}
