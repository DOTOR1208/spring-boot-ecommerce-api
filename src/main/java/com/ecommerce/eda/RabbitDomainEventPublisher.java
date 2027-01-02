package com.ecommerce.eda;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.MessagePropertiesBuilder;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.connection.CorrelationData.Confirm;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import com.ecommerce.config.RabbitMqConfig;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Publishes domain events to RabbitMQ with persistent delivery mode and synchronous Publisher Confirms.
 *
 * <p>Guarantees that callers (Fast-Path or {@code DomainOutboxPoller}) only treat a publish as succeeded
 * after RabbitMQ confirms durable receipt AND does not return the message as unroutable.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RabbitDomainEventPublisher {

    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;
    private final EdaProperties edaProperties;

    public void publish(final String routingKey, final DomainEventEnvelope envelope) {
        byte[] body;
        try {
            body = this.objectMapper.writeValueAsBytes(envelope);
        } catch (JsonProcessingException ex) {
            throw new DomainEventPublishException(
                    "Failed to serialize DomainEventEnvelope eventId=" + envelope.eventId(), ex);
        }

        MessageProperties props = MessagePropertiesBuilder.newInstance()
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setContentEncoding(StandardCharsets.UTF_8.name())
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .setMessageId(envelope.eventId())
                .setCorrelationId(envelope.correlationId())
                .setHeader(EdaRoutingKeys.HEADER_EVENT_TYPE, envelope.eventType())
                .setHeader(EdaRoutingKeys.HEADER_SCHEMA_VERSION, envelope.schemaVersion())
                .setHeader(EdaRoutingKeys.HEADER_CORRELATION_ID, envelope.correlationId())
                .build();

        Message message = MessageBuilder.withBody(body)
                .andProperties(props)
                .build();

        sendAndAwaitConfirm(RabbitMqConfig.MAIN_EXCHANGE, routingKey, message, envelope.eventId());
    }

    /**
     * Publishes a failed consumer message to the non-blocking TTL retry exchange with an incremented
     * {@code x-retry-count} header and per-message expiration, awaiting broker confirm before returning.
     */
    public void publishToRetryQueue(
            final String originalRoutingKey,
            final Message originalMessage,
            final int nextRetryCount,
            final long delayMillis,
            final String lastError) {
        MessageProperties retryProps = new MessageProperties();
        retryProps.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        retryProps.setContentEncoding(StandardCharsets.UTF_8.name());
        retryProps.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        retryProps.setExpiration(String.valueOf(Math.max(1L, delayMillis)));

        MessageProperties srcProps = originalMessage.getMessageProperties();
        if (srcProps != null) {
            if (srcProps.getMessageId() != null) {
                retryProps.setMessageId(srcProps.getMessageId());
            }
            if (srcProps.getCorrelationId() != null) {
                retryProps.setCorrelationId(srcProps.getCorrelationId());
            }
            srcProps.getHeaders().forEach(retryProps::setHeader);
        }
        retryProps.setHeader(EdaRoutingKeys.HEADER_RETRY_COUNT, nextRetryCount);
        if (lastError != null) {
            retryProps.setHeader(EdaRoutingKeys.HEADER_LAST_ERROR, lastError);
        }

        Message retryMessage = MessageBuilder.withBody(originalMessage.getBody())
                .andProperties(retryProps)
                .build();

        String correlationId = srcProps != null && srcProps.getMessageId() != null
                ? srcProps.getMessageId() + ":retry:" + nextRetryCount
                : "retry:" + nextRetryCount;

        sendAndAwaitConfirm(RabbitMqConfig.RETRY_EXCHANGE, originalRoutingKey, retryMessage, correlationId);
    }

    private void sendAndAwaitConfirm(
            final String exchange,
            final String routingKey,
            final Message message,
            final String confirmId) {
        CorrelationData correlationData = new CorrelationData(confirmId);
        long timeoutMs = Math.max(500L, this.edaProperties.getPublishConfirmTimeoutMs());
        try {
            this.rabbitTemplate.send(exchange, routingKey, message, correlationData);
            Confirm confirm = correlationData.getFuture().get(timeoutMs, TimeUnit.MILLISECONDS);
            if (confirm == null || !confirm.isAck()) {
                String reason = confirm != null ? confirm.getReason() : "null confirm";
                throw new DomainEventPublishException(
                        "RabbitMQ NACKed publish [exchange=" + exchange + ", routingKey=" + routingKey
                                + ", id=" + confirmId + "]: " + reason);
            }
            if (correlationData.getReturned() != null) {
                throw new DomainEventPublishException(
                        "RabbitMQ returned unroutable message [exchange=" + exchange + ", routingKey=" + routingKey
                                + ", replyText=" + correlationData.getReturned().getReplyText() + "]");
            }
        } catch (DomainEventPublishException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new DomainEventPublishException(
                    "Interrupted waiting for RabbitMQ publisher confirm [id=" + confirmId + "]", ex);
        } catch (TimeoutException | ExecutionException | RuntimeException ex) {
            throw new DomainEventPublishException(
                    "Failed to confirm RabbitMQ publish [exchange=" + exchange + ", routingKey=" + routingKey
                            + ", id=" + confirmId + "]: " + ex.getMessage(), ex);
        }
    }
}
