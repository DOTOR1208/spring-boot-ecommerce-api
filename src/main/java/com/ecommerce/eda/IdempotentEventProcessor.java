package com.ecommerce.eda;

import java.io.IOException;
import java.util.function.Consumer;

import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import com.ecommerce.model.DomainInboxEvent;
import com.ecommerce.repository.DomainInboxRepository;
import com.ecommerce.utils.DatabaseConstraintUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;

import lombok.extern.slf4j.Slf4j;

/**
 * Reusable consumer execution engine providing:
 * <ul>
 *     <li>Atomic Inbox deduplication ({@code UNIQUE(consumer_name, event_id)}) + business handler in one DB TX.</li>
 *     <li>Strict Manual {@code basicAck} executed ONLY AFTER the local DB transaction commits.</li>
 *     <li>Non-blocking TTL Retry Queue routing for transient failures (zero head-of-line blocking).</li>
 *     <li>Immediate Poison-Pill {@code basicNack(requeue=false)} routing to DLX/DLQ without wasted retries.</li>
 *     <li>SLF4J MDC propagation of {@code correlationId} and {@code eventId}.</li>
 * </ul>
 */
@Slf4j
@Component
public class IdempotentEventProcessor {

    private static final int MAX_ERROR_LENGTH = 300;

    public enum ProcessOutcome {
        PROCESSED,
        DUPLICATE_SKIPPED,
        RETRIED,
        DEAD_LETTERED
    }

    private final DomainInboxRepository inboxRepository;
    private final RabbitDomainEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;
    private final EdaProperties properties;
    private final TransactionTemplate txTemplate;
    private final TransactionTemplate readOnlyRequiresNewTx;

    public IdempotentEventProcessor(
            final DomainInboxRepository inboxRepository,
            final RabbitDomainEventPublisher eventPublisher,
            final ObjectMapper objectMapper,
            final EdaProperties properties,
            final PlatformTransactionManager transactionManager) {
        this.inboxRepository = inboxRepository;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
        this.properties = properties;

        this.txTemplate = new TransactionTemplate(transactionManager);
        this.txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);

        this.readOnlyRequiresNewTx = new TransactionTemplate(transactionManager);
        this.readOnlyRequiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readOnlyRequiresNewTx.setReadOnly(true);
    }

    public ProcessOutcome process(
            final String consumerName,
            final Message message,
            final Channel channel,
            final Consumer<DomainEventEnvelope> handler) throws IOException {
        MessageProperties props = message.getMessageProperties();
        long deliveryTag = props != null ? props.getDeliveryTag() : 0L;
        String routingKey = props != null ? props.getReceivedRoutingKey() : "";
        int retryCount = extractRetryCount(props);

        DomainEventEnvelope envelope;
        try {
            envelope = this.objectMapper.readValue(message.getBody(), DomainEventEnvelope.class);
            if (envelope == null
                    || !StringUtils.hasText(envelope.eventId())
                    || !StringUtils.hasText(envelope.eventType())) {
                throw new NonRetryableEventException("Envelope missing mandatory eventId or eventType");
            }
        } catch (Exception ex) {
            log.error("Poison-pill message on consumer '{}' (routingKey={}): {}; routing immediately to DLQ",
                    consumerName, routingKey, ex.getMessage());
            channel.basicNack(deliveryTag, false, false);
            return ProcessOutcome.DEAD_LETTERED;
        }

        String correlationId = StringUtils.hasText(envelope.correlationId()) ? envelope.correlationId() : "none";
        MDC.put(EdaRoutingKeys.MDC_CORRELATION_ID, correlationId);
        MDC.put(EdaRoutingKeys.MDC_EVENT_ID, envelope.eventId());
        try {
            return executeWithInboxAndAck(consumerName, envelope, message, channel, deliveryTag, routingKey, retryCount, handler);
        } finally {
            MDC.remove(EdaRoutingKeys.MDC_CORRELATION_ID);
            MDC.remove(EdaRoutingKeys.MDC_EVENT_ID);
        }
    }

    private ProcessOutcome executeWithInboxAndAck(
            final String consumerName,
            final DomainEventEnvelope envelope,
            final Message message,
            final Channel channel,
            final long deliveryTag,
            final String routingKey,
            final int retryCount,
            final Consumer<DomainEventEnvelope> handler) throws IOException {
        try {
            Boolean newlyProcessed = this.txTemplate.execute(status -> {
                if (this.inboxRepository.existsByConsumerNameAndEventId(consumerName, envelope.eventId())) {
                    return Boolean.FALSE;
                }
                this.inboxRepository.saveAndFlush(DomainInboxEvent.of(consumerName, envelope));
                handler.accept(envelope);
                return Boolean.TRUE;
            });

            // Manual ACK strictly AFTER local DB transaction has committed
            channel.basicAck(deliveryTag, false);
            if (Boolean.FALSE.equals(newlyProcessed)) {
                log.info("Duplicate event skipped by Inbox [consumer={}, eventId={}, type={}]",
                        consumerName, envelope.eventId(), envelope.eventType());
                return ProcessOutcome.DUPLICATE_SKIPPED;
            }
            log.info("Processed event successfully [consumer={}, eventId={}, type={}]",
                    consumerName, envelope.eventId(), envelope.eventType());
            return ProcessOutcome.PROCESSED;

        } catch (DataIntegrityViolationException ex) {
            if (DatabaseConstraintUtils.isUniqueConstraintViolation(ex) && isAlreadyInInbox(consumerName, envelope.eventId())) {
                log.info("Concurrent duplicate event deduplicated via Inbox UK [consumer={}, eventId={}]",
                        consumerName, envelope.eventId());
                channel.basicAck(deliveryTag, false);
                return ProcessOutcome.DUPLICATE_SKIPPED;
            }
            log.error("Non-retryable data integrity failure [consumer={}, eventId={}]: {}; routing to DLQ",
                    consumerName, envelope.eventId(), ex.getMessage());
            channel.basicNack(deliveryTag, false, false);
            return ProcessOutcome.DEAD_LETTERED;

        } catch (NonRetryableEventException | IllegalArgumentException ex) {
            log.error("Non-retryable poison-pill failure [consumer={}, eventId={}, type={}]: {}; routing to DLQ",
                    consumerName, envelope.eventId(), envelope.eventType(), ex.getMessage());
            channel.basicNack(deliveryTag, false, false);
            return ProcessOutcome.DEAD_LETTERED;

        } catch (RuntimeException ex) {
            int maxRetries = Math.max(0, this.properties.getConsumerMaxRetries());
            if (retryCount < maxRetries) {
                int nextRetryCount = retryCount + 1;
                long delayMs = Math.max(50L, this.properties.getConsumerRetryDelayMs());
                log.warn("Transient consumer failure [consumer={}, eventId={}, attempt={}/{}]: {}; "
                                + "scheduling non-blocking retry in {} ms",
                        consumerName, envelope.eventId(), nextRetryCount, maxRetries, ex.getMessage(), delayMs);
                try {
                    this.eventPublisher.publishToRetryQueue(
                            routingKey,
                            message,
                            nextRetryCount,
                            delayMs,
                            truncateError(ex)
                    );
                    channel.basicAck(deliveryTag, false);
                    return ProcessOutcome.RETRIED;
                } catch (RuntimeException retryPublishEx) {
                    log.error("Failed to publish retry message for eventId={}; requeuing original delivery: {}",
                            envelope.eventId(), retryPublishEx.getMessage());
                    channel.basicNack(deliveryTag, false, true);
                    throw retryPublishEx;
                }
            }

            log.error("Consumer retries exhausted [consumer={}, eventId={}, retries={}]: {}; routing to DLQ",
                    consumerName, envelope.eventId(), retryCount, ex.getMessage());
            channel.basicNack(deliveryTag, false, false);
            return ProcessOutcome.DEAD_LETTERED;
        }
    }

    private boolean isAlreadyInInbox(final String consumerName, final String eventId) {
        Boolean exists = this.readOnlyRequiresNewTx.execute(
                status -> this.inboxRepository.existsByConsumerNameAndEventId(consumerName, eventId));
        return Boolean.TRUE.equals(exists);
    }

    private int extractRetryCount(final MessageProperties props) {
        if (props == null || props.getHeaders() == null) {
            return 0;
        }
        Object raw = props.getHeaders().get(EdaRoutingKeys.HEADER_RETRY_COUNT);
        if (raw instanceof Number number) {
            return Math.max(0, number.intValue());
        }
        if (raw instanceof String str) {
            try {
                return Math.max(0, Integer.parseInt(str));
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    private String truncateError(final Throwable ex) {
        String raw = ex.getClass().getSimpleName() + ": " + (ex.getMessage() != null ? ex.getMessage() : "no message");
        return raw.length() <= MAX_ERROR_LENGTH ? raw : raw.substring(0, MAX_ERROR_LENGTH);
    }
}
