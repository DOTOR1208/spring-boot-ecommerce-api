package com.ecommerce.service.impl;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.ecommerce.eda.DomainEventEnvelope;
import com.ecommerce.eda.EdaProperties;
import com.ecommerce.model.DomainOutboxEvent;
import com.ecommerce.model.DomainOutboxStatus;
import com.ecommerce.repository.DomainOutboxRepository;
import com.ecommerce.service.DomainOutboxService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * Durable recovery poller for {@code domain_outbox_events}.
 *
 * <p>Claims due {@code PENDING} or expired-lease {@code PROCESSING} rows in a short
 * {@code FOR UPDATE SKIP LOCKED} transaction, publishes to RabbitMQ with Publisher Confirms strictly
 * outside any DB transaction, and completes DB state transitions fenced by {@code claimToken}.
 */
@Slf4j
@Component
public class DomainOutboxPoller {

    private static final int MAX_ERROR_LENGTH = 500;
    private static final int MAX_BATCHES_PER_TICK = 10;

    public record ClaimedDomainEvent(
            Long id,
            String eventId,
            String aggregateType,
            String aggregateId,
            String eventType,
            String routingKey,
            String correlationId,
            String causationId,
            String schemaVersion,
            String payloadJson,
            Instant createdAt,
            int retryCount,
            String claimToken) {

        static ClaimedDomainEvent from(final DomainOutboxEvent entity) {
            return new ClaimedDomainEvent(
                    entity.getId(),
                    entity.getEventId(),
                    entity.getAggregateType(),
                    entity.getAggregateId(),
                    entity.getEventType(),
                    entity.getRoutingKey(),
                    entity.getCorrelationId(),
                    entity.getCausationId(),
                    entity.getSchemaVersion(),
                    entity.getPayload(),
                    entity.getCreatedAt(),
                    entity.getRetryCount(),
                    entity.getClaimToken()
            );
        }
    }

    private final DomainOutboxRepository outboxRepository;
    private final DomainOutboxService outboxService;
    private final ObjectMapper objectMapper;
    private final EdaProperties properties;
    private final TransactionTemplate requiresNewTx;
    private Clock clock = Clock.systemUTC();

    public DomainOutboxPoller(
            final DomainOutboxRepository outboxRepository,
            final DomainOutboxService outboxService,
            final ObjectMapper objectMapper,
            final EdaProperties properties,
            final PlatformTransactionManager transactionManager) {
        this.outboxRepository = outboxRepository;
        this.outboxService = outboxService;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Scheduled(fixedDelayString = "${app.eda.outbox-poll-delay-ms:2000}")
    public void scheduledPoll() {
        if (!this.properties.isOutboxPollerEnabled()) {
            return;
        }
        try {
            int batches = 0;
            while (batches < MAX_BATCHES_PER_TICK) {
                int claimed = pollOnce();
                batches++;
                if (claimed < this.properties.getOutboxBatchSize()) {
                    break;
                }
            }
        } catch (RuntimeException ex) {
            log.error("Domain outbox poll cycle failed: {}", ex.getMessage(), ex);
        }
    }

    public int pollOnce() {
        List<ClaimedDomainEvent> claimed = claimBatch();
        for (ClaimedDomainEvent event : claimed) {
            processClaimedEvent(event);
        }
        return claimed.size();
    }

    public List<ClaimedDomainEvent> claimBatch() {
        String claimToken = UUID.randomUUID().toString();
        Instant now = Instant.now(this.clock);
        Instant leaseUntil = now.plusMillis(Math.max(1000L, this.properties.getOutboxLeaseDurationMs()));
        int batchSize = Math.max(1, this.properties.getOutboxBatchSize());

        List<ClaimedDomainEvent> result = this.requiresNewTx.execute(status -> {
            List<DomainOutboxEvent> rows = this.outboxRepository.findClaimableBatchForUpdate(now, batchSize);
            if (rows.isEmpty()) {
                return List.of();
            }
            List<ClaimedDomainEvent> snapshots = new ArrayList<>(rows.size());
            for (DomainOutboxEvent row : rows) {
                row.claim(claimToken, leaseUntil);
                snapshots.add(ClaimedDomainEvent.from(row));
            }
            this.outboxRepository.saveAllAndFlush(rows);
            return snapshots;
        });
        return result != null ? result : List.of();
    }

    public void processClaimedEvent(final ClaimedDomainEvent event) {
        try {
            JsonNode payloadNode = this.objectMapper.readTree(event.payloadJson());
            DomainEventEnvelope envelope = new DomainEventEnvelope(
                    event.eventId(),
                    event.eventType(),
                    event.schemaVersion(),
                    event.aggregateType(),
                    event.aggregateId(),
                    event.correlationId(),
                    event.causationId(),
                    event.createdAt(),
                    payloadNode
            );
            this.outboxService.dispatchToBroker(event.routingKey(), envelope);
        } catch (Exception ex) {
            handleDeliveryFailure(event, ex);
            return;
        }
        completeAsPublished(event, Instant.now(this.clock));
    }

    public long computeEqualJitterBackoffMs(final int retryCount) {
        long baseMs = Math.max(1L, this.properties.getOutboxBackoffBaseMs());
        long maxMs = Math.max(baseMs, this.properties.getOutboxBackoffMaxMs());
        int shift = Math.min(Math.max(0, retryCount - 1), 30);
        long multiplier = 1L << shift;
        long rawBase = (multiplier > Long.MAX_VALUE / baseMs) ? maxMs : baseMs * multiplier;
        long capped = Math.min(rawBase, maxMs);
        long half = capped / 2L;
        long jitterBound = Math.max(1L, capped - half + 1L);
        return half + ThreadLocalRandom.current().nextLong(jitterBound);
    }

    public void setClock(final Clock clock) {
        this.clock = clock;
    }

    private void completeAsPublished(final ClaimedDomainEvent event, final Instant publishedAt) {
        Integer updated = this.requiresNewTx.execute(status -> this.outboxRepository.markPublishedIfClaimed(
                event.id(),
                DomainOutboxStatus.PROCESSING,
                event.claimToken(),
                DomainOutboxStatus.PUBLISHED,
                publishedAt
        ));
        if (updated == null || updated == 0) {
            log.warn("Stale claim rejected while marking domain outbox eventId={} PUBLISHED", event.eventId());
        }
    }

    private void handleDeliveryFailure(final ClaimedDomainEvent event, final Throwable ex) {
        Instant now = Instant.now(this.clock);
        int nextRetryCount = event.retryCount() + 1;
        int maxRetries = Math.max(1, this.properties.getOutboxMaxRetries());
        String errorMessage = truncateError(ex);

        if (nextRetryCount >= maxRetries) {
            Integer updated = this.requiresNewTx.execute(status -> this.outboxRepository.markDeadIfClaimed(
                    event.id(),
                    DomainOutboxStatus.PROCESSING,
                    event.claimToken(),
                    DomainOutboxStatus.DEAD,
                    nextRetryCount,
                    errorMessage
            ));
            if (updated != null && updated == 1) {
                log.error("Domain outbox eventId={} ({} -> {}) moved to DEAD after {} retries: {}",
                        event.eventId(), event.eventType(), event.routingKey(), nextRetryCount, errorMessage);
            } else {
                log.warn("Stale claim rejected while moving domain outbox eventId={} to DEAD", event.eventId());
            }
            return;
        }

        long backoffMs = computeEqualJitterBackoffMs(nextRetryCount);
        Instant nextRetryAt = now.plusMillis(backoffMs);
        Integer updated = this.requiresNewTx.execute(status -> this.outboxRepository.rescheduleIfClaimed(
                event.id(),
                DomainOutboxStatus.PROCESSING,
                event.claimToken(),
                DomainOutboxStatus.PENDING,
                nextRetryCount,
                nextRetryAt,
                errorMessage
        ));
        if (updated != null && updated == 1) {
            log.warn("Domain outbox eventId={} ({}) publish failed (retry {}/{}); rescheduled in {} ms: {}",
                    event.eventId(), event.eventType(), nextRetryCount, maxRetries, backoffMs, errorMessage);
        } else {
            log.warn("Stale claim rejected while rescheduling domain outbox eventId={}", event.eventId());
        }
    }

    private String truncateError(final Throwable ex) {
        String raw = ex.getClass().getSimpleName() + ": " + (ex.getMessage() != null ? ex.getMessage() : "no message");
        return raw.length() <= MAX_ERROR_LENGTH ? raw : raw.substring(0, MAX_ERROR_LENGTH);
    }
}
