package com.ecommerce.service;

import com.ecommerce.eda.DomainEventEnvelope;

/**
 * Transactional Outbox service for reliable publication of domain and saga events to RabbitMQ.
 */
public interface DomainOutboxService {

    /**
     * Persists an outbox event atomically inside the caller's active DB transaction and schedules
     * an {@code afterCommit} fast-path publish with Publisher Confirms.
     *
     * @return the generated globally unique {@code eventId}
     */
    String enqueue(
            String aggregateType,
            String aggregateId,
            String eventType,
            String routingKey,
            String correlationId,
            String causationId,
            Object payload);

    /**
     * Dispatches a serialized outbox event directly to RabbitMQ outside any DB transaction.
     */
    void dispatchToBroker(String routingKey, DomainEventEnvelope envelope);
}
