package com.ecommerce.model;

import java.time.Instant;

import com.ecommerce.eda.DomainEventEnvelope;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Multi-consumer Inbox deduplication record persisted atomically inside each consumer's local DB transaction.
 *
 * <p>The unique key is {@code (consumer_name, event_id)} — NOT {@code event_id} alone — so multiple
 * independent consumers (e.g., notifications, analytics, saga orchestrator) can each process the same
 * domain event independently while still rejecting broker redeliveries per consumer.
 */
@Entity
@Table(
        name = "domain_inbox_events",
        uniqueConstraints = {
            @UniqueConstraint(name = "uk_inbox_consumer_event", columnNames = {"consumer_name", "event_id"})
        }
)
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DomainInboxEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "consumer_name", nullable = false, length = 80)
    private String consumerName;

    @Column(name = "event_id", nullable = false, length = 64)
    private String eventId;

    @Column(name = "event_type", nullable = false, length = 80)
    private String eventType;

    @Column(name = "correlation_id", nullable = false, length = 64)
    private String correlationId;

    @Column(name = "received_at", nullable = false)
    private Instant receivedAt;

    public static DomainInboxEvent of(final String consumerName, final DomainEventEnvelope envelope) {
        return DomainInboxEvent.builder()
                .consumerName(consumerName)
                .eventId(envelope.eventId())
                .eventType(envelope.eventType())
                .correlationId(envelope.correlationId())
                .receivedAt(Instant.now())
                .build();
    }
}
