package com.ecommerce.service.impl;

import java.time.Instant;
import java.util.UUID;

import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import com.ecommerce.eda.DomainEventEnvelope;
import com.ecommerce.eda.EdaRoutingKeys;
import com.ecommerce.eda.RabbitDomainEventPublisher;
import com.ecommerce.model.DomainOutboxEvent;
import com.ecommerce.model.DomainOutboxStatus;
import com.ecommerce.repository.DomainOutboxRepository;
import com.ecommerce.service.DomainOutboxService;
import com.ecommerce.utils.TransactionUtils;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class DomainOutboxServiceImpl implements DomainOutboxService {

    private final DomainOutboxRepository outboxRepository;
    private final RabbitDomainEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate requiresNewTx;

    public DomainOutboxServiceImpl(
            final DomainOutboxRepository outboxRepository,
            final RabbitDomainEventPublisher eventPublisher,
            final ObjectMapper objectMapper,
            final PlatformTransactionManager transactionManager) {
        this.outboxRepository = outboxRepository;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public String enqueue(
            final String aggregateType,
            final String aggregateId,
            final String eventType,
            final String routingKey,
            final String correlationId,
            final String causationId,
            final Object payload) {
        Instant now = Instant.now();
        String eventId = UUID.randomUUID().toString();
        String effectiveCorrelationId = resolveCorrelationId(correlationId);

        JsonNode payloadNode = this.objectMapper.valueToTree(payload);
        String payloadJson;
        try {
            payloadJson = this.objectMapper.writeValueAsString(payloadNode);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize domain event payload for " + eventType, ex);
        }

        DomainOutboxEvent outboxEvent = DomainOutboxEvent.builder()
                .eventId(eventId)
                .aggregateType(aggregateType)
                .aggregateId(aggregateId)
                .eventType(eventType)
                .routingKey(routingKey)
                .correlationId(effectiveCorrelationId)
                .causationId(causationId)
                .schemaVersion(EdaRoutingKeys.SCHEMA_VERSION_V1)
                .payload(payloadJson)
                .status(DomainOutboxStatus.PENDING)
                .retryCount(0)
                .nextRetryAt(now)
                .createdAt(now)
                .build();

        DomainOutboxEvent saved = this.outboxRepository.save(outboxEvent);
        final Long outboxId = saved.getId();
        final DomainEventEnvelope envelope = new DomainEventEnvelope(
                eventId,
                eventType,
                EdaRoutingKeys.SCHEMA_VERSION_V1,
                aggregateType,
                aggregateId,
                effectiveCorrelationId,
                causationId,
                now,
                payloadNode
        );

        TransactionUtils.afterCommit(() -> executeFastPath(outboxId, routingKey, envelope));
        return eventId;
    }

    @Override
    public void dispatchToBroker(final String routingKey, final DomainEventEnvelope envelope) {
        this.eventPublisher.publish(routingKey, envelope);
    }

    private void executeFastPath(
            final Long outboxId,
            final String routingKey,
            final DomainEventEnvelope envelope) {
        try {
            dispatchToBroker(routingKey, envelope);
        } catch (RuntimeException ex) {
            log.warn("Domain outbox fast path failed for eventId={} ({} -> {}); leaving PENDING for poller: {}",
                    envelope.eventId(), envelope.eventType(), routingKey, ex.getMessage());
            return;
        }
        markPublishedFromPendingSafe(outboxId, envelope.eventId(), Instant.now());
    }

    private void markPublishedFromPendingSafe(
            final Long outboxId,
            final String eventId,
            final Instant publishedAt) {
        if (outboxId == null) {
            return;
        }
        try {
            this.requiresNewTx.execute(status -> this.outboxRepository.markPublishedFromPending(
                    outboxId,
                    DomainOutboxStatus.PENDING,
                    DomainOutboxStatus.PUBLISHED,
                    publishedAt
            ));
        } catch (RuntimeException ex) {
            log.warn("Domain outbox fast path published eventId={} to RabbitMQ but failed to mark PUBLISHED "
                    + "(poller + consumer inbox will reconcile idempotently): {}", eventId, ex.getMessage());
        }
    }

    private String resolveCorrelationId(final String explicit) {
        if (StringUtils.hasText(explicit)) {
            return explicit;
        }
        String fromMdc = MDC.get(EdaRoutingKeys.MDC_CORRELATION_ID);
        if (StringUtils.hasText(fromMdc)) {
            return fromMdc;
        }
        return UUID.randomUUID().toString();
    }
}
