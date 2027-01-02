package com.ecommerce.eda;

import java.time.Instant;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Standardized event envelope published over RabbitMQ carrying tracing and schema metadata.
 */
public record DomainEventEnvelope(
        String eventId,
        String eventType,
        String schemaVersion,
        String aggregateType,
        String aggregateId,
        String correlationId,
        String causationId,
        Instant occurredAt,
        JsonNode payload) {
}
