package com.ecommerce.eda;

/**
 * Thrown when RabbitMQ rejects, returns as unroutable, or fails to confirm a published message
 * within the configured Publisher Confirm timeout.
 */
public class DomainEventPublishException extends RuntimeException {

    public DomainEventPublishException(final String message) {
        super(message);
    }

    public DomainEventPublishException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
