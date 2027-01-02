package com.ecommerce.eda;

import java.io.IOException;
import java.time.Instant;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import com.ecommerce.config.RabbitMqConfig;
import com.ecommerce.model.OrderNotification;
import com.ecommerce.repository.OrderNotificationRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Asynchronous consumer listening to {@code q.order.notifications} and persisting
 * idempotent order notifications atomically alongside its Inbox record.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderNotificationConsumer {

    public static final String CONSUMER_NAME = "order-notification-consumer";

    private final IdempotentEventProcessor eventProcessor;
    private final OrderNotificationRepository notificationRepository;
    private final ObjectMapper objectMapper;

    @RabbitListener(queues = RabbitMqConfig.ORDER_NOTIFICATIONS_QUEUE)
    public void onOrderEvent(final Message message, final Channel channel) throws IOException {
        this.eventProcessor.process(CONSUMER_NAME, message, channel, this::handleEnvelope);
    }

    private void handleEnvelope(final DomainEventEnvelope envelope) {
        if (!EdaRoutingKeys.ORDER_COMPLETED_EVENT_TYPE.equals(envelope.eventType())) {
            throw new NonRetryableEventException("Unsupported eventType for OrderNotificationConsumer: " + envelope.eventType());
        }
        if (envelope.payload() == null || envelope.payload().isNull()) {
            throw new NonRetryableEventException("Missing payload for OrderCompletedEvent eventId=" + envelope.eventId());
        }

        OrderCompletedPayload payload;
        try {
            payload = this.objectMapper.treeToValue(envelope.payload(), OrderCompletedPayload.class);
        } catch (JsonProcessingException ex) {
            throw new NonRetryableEventException("Invalid OrderCompletedPayload JSON for eventId=" + envelope.eventId(), ex);
        }

        if (payload == null || payload.orderId() == null || payload.userId() == null) {
            throw new NonRetryableEventException("OrderCompletedPayload missing required orderId/userId for eventId=" + envelope.eventId());
        }

        String text = String.format(
                "Order #%d completed for user '%s' (%d item(s), total=%.2f)",
                payload.orderId(),
                payload.username() != null ? payload.username() : "unknown",
                payload.itemCount(),
                payload.totalAmount()
        );

        OrderNotification notification = OrderNotification.builder()
                .orderId(payload.orderId())
                .userId(payload.userId())
                .eventId(envelope.eventId())
                .notificationType("ORDER_COMPLETED")
                .correlationId(envelope.correlationId())
                .message(text)
                .createdAt(Instant.now())
                .build();

        this.notificationRepository.save(notification);
        log.info("Persisted ORDER_COMPLETED notification for orderId={} (eventId={})",
                payload.orderId(), envelope.eventId());
    }
}
