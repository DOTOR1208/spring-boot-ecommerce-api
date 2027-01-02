package com.ecommerce.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.ecommerce.config.RabbitMqConfig;
import com.ecommerce.dto.request.CartRequestDto;
import com.ecommerce.dto.request.ProductRequestDto;
import com.ecommerce.eda.DomainEventEnvelope;
import com.ecommerce.eda.EdaRoutingKeys;
import com.ecommerce.eda.IdempotentEventProcessor;
import com.ecommerce.eda.IdempotentEventProcessor.ProcessOutcome;
import com.ecommerce.eda.OrderCompletedPayload;
import com.ecommerce.eda.OrderNotificationConsumer;
import com.ecommerce.eda.RabbitDomainEventPublisher;
import com.ecommerce.eda.RetryableEventException;
import com.ecommerce.model.DomainOutboxEvent;
import com.ecommerce.model.DomainOutboxStatus;
import com.ecommerce.model.OrderNotification;
import com.ecommerce.repository.DomainInboxRepository;
import com.ecommerce.repository.DomainOutboxRepository;
import com.ecommerce.repository.OrderNotificationRepository;
import com.ecommerce.service.impl.DomainOutboxPoller;
import com.fasterxml.jackson.databind.JsonNode;
import com.rabbitmq.client.GetResponse;

@DisplayName("PR #41 EDA Backbone Integration Tests (RabbitMQ 3.13 + MySQL 8 Outbox/Inbox/Retry/DLQ)")
class EdaOutboxInboxIntegrationTest extends BaseIntegrationTest {

    @Autowired
    private DomainOutboxRepository domainOutboxRepository;

    @Autowired
    private DomainInboxRepository domainInboxRepository;

    @Autowired
    private OrderNotificationRepository orderNotificationRepository;

    @Autowired
    private DomainOutboxPoller domainOutboxPoller;

    @Autowired
    private RabbitDomainEventPublisher eventPublisher;

    @Autowired
    private IdempotentEventProcessor idempotentEventProcessor;

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Autowired
    private AmqpAdmin amqpAdmin;

    @Autowired
    private TopicExchange mainEventsExchange;

    @Test
    @DisplayName("E1 & E2: Checkout atomically writes Outbox, RabbitMQ delivers OrderCompleted -> Notification, duplicate redelivery skipped, and multi-consumer Inbox isolates consumers")
    void e1_e2_checkoutOutboxToNotification_DuplicateSkipped_AndMultiConsumerIsolated() throws Exception {
        String adminToken = createAdminAndGetToken("admin_eda_e1");
        Integer productId = createProductViaApi(adminToken, "EDA Mechanical Keyboard", 97001, 5, 199.0);

        String userToken = createUserAndGetToken("user_eda_e1");
        HttpHeaders userHeaders = createAuthHeaders(userToken);

        // 1. Add item and checkout -> Outbox event created atomically and fast-path publishes to RabbitMQ
        restTemplate.postForEntity(
                "/api/cart/items",
                new HttpEntity<>(CartRequestDto.builder().productId(productId).quantity(2).build(), userHeaders),
                JsonNode.class
        );
        ResponseEntity<JsonNode> checkoutRes = restTemplate.postForEntity(
                "/api/orders/checkout",
                new HttpEntity<>(userHeaders),
                JsonNode.class
        );
        assertThat(checkoutRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        Integer orderId = checkoutRes.getBody().get("data").get("orderId").asInt();

        // Wait for async RabbitMQ consumer to persist OrderNotification + Inbox
        List<OrderNotification> notifications = awaitCondition(
                () -> {
                    List<OrderNotification> list = orderNotificationRepository.findByOrderIdOrderByIdAsc(orderId);
                    return list.isEmpty() ? null : list;
                },
                10_000L
        );

        assertThat(notifications).hasSize(1);
        OrderNotification savedNotif = notifications.get(0);
        assertThat(savedNotif.getNotificationType()).isEqualTo("ORDER_COMPLETED");
        assertThat(savedNotif.getMessage()).contains("Order #" + orderId);

        List<DomainOutboxEvent> outboxEvents = domainOutboxRepository
                .findByAggregateTypeAndAggregateIdOrderByIdAsc("ORDER", String.valueOf(orderId));
        assertThat(outboxEvents).hasSize(1);
        DomainOutboxEvent outbox = outboxEvents.get(0);
        assertThat(outbox.getStatus()).isEqualTo(DomainOutboxStatus.PUBLISHED);
        assertThat(outbox.getPublishedAt()).isNotNull();
        assertThat(savedNotif.getEventId()).isEqualTo(outbox.getEventId());
        assertThat(savedNotif.getCorrelationId()).isEqualTo(outbox.getCorrelationId());
        assertThat(domainInboxRepository.existsByConsumerNameAndEventId(
                OrderNotificationConsumer.CONSUMER_NAME, outbox.getEventId())).isTrue();

        // 2. E2a: Simulate broker duplicate redelivery of the exact same eventId -> Inbox skips duplicate
        DomainEventEnvelope duplicateEnvelope = new DomainEventEnvelope(
                outbox.getEventId(),
                outbox.getEventType(),
                outbox.getSchemaVersion(),
                outbox.getAggregateType(),
                outbox.getAggregateId(),
                outbox.getCorrelationId(),
                outbox.getCausationId(),
                outbox.getCreatedAt(),
                objectMapper.readTree(outbox.getPayload())
        );
        eventPublisher.publish(EdaRoutingKeys.ORDER_COMPLETED_ROUTING_KEY, duplicateEnvelope);

        // Give RabbitMQ consumer time to consume and ACK the duplicate, then verify still exactly 1 notification
        awaitQueueEmpty(RabbitMqConfig.ORDER_NOTIFICATIONS_QUEUE, 5_000L);
        assertThat(orderNotificationRepository.findByOrderIdOrderByIdAsc(orderId)).hasSize(1);

        // 3. E2b: A second independent consumer reading the exact same eventId MUST process it (PK includes consumer_name)
        String secondConsumer = "order-analytics-consumer";
        assertThat(domainInboxRepository.existsByConsumerNameAndEventId(secondConsumer, outbox.getEventId())).isFalse();

        String tempQueueName = "q.test.eda.second." + UUID.randomUUID();
        Queue tempQueue = QueueBuilder.nonDurable(tempQueueName).autoDelete().build();
        amqpAdmin.declareQueue(tempQueue);
        amqpAdmin.declareBinding(BindingBuilder.bind(tempQueue).to(mainEventsExchange).with("test.eda.second"));
        try {
            eventPublisher.publish("test.eda.second", duplicateEnvelope);
            ProcessOutcome secondOutcome = consumeSingleWithProcessor(tempQueueName, secondConsumer, env -> { });
            assertThat(secondOutcome).isEqualTo(ProcessOutcome.PROCESSED);
            assertThat(domainInboxRepository.existsByConsumerNameAndEventId(secondConsumer, outbox.getEventId())).isTrue();
        } finally {
            amqpAdmin.deleteQueue(tempQueueName);
        }

        // 4. Failed checkout (out of stock -> rollback) MUST NOT leave any Outbox row
        long outboxCountBeforeRollback = domainOutboxRepository.count();
        restTemplate.postForEntity(
                "/api/cart/items",
                new HttpEntity<>(CartRequestDto.builder().productId(productId).quantity(10).build(), userHeaders),
                JsonNode.class
        );
        ResponseEntity<JsonNode> failedCheckout = restTemplate.postForEntity(
                "/api/orders/checkout",
                new HttpEntity<>(userHeaders),
                JsonNode.class
        );
        assertThat(failedCheckout.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(domainOutboxRepository.count()).isEqualTo(outboxCountBeforeRollback);
    }

    @Test
    @DisplayName("E3: Transient consumer error routes through real RabbitMQ TTL retry queue and succeeds on attempt 2 with Inbox rollback on attempt 1")
    void e3_transientFailure_RoutesThroughRealTtlRetryQueue_AndSucceedsOnRetry() throws Exception {
        String routingKey = "test.eda.retry." + UUID.randomUUID();
        String queueName = "q.test.eda.retry." + UUID.randomUUID();
        String consumerName = "test-retry-consumer-" + UUID.randomUUID();
        String eventId = UUID.randomUUID().toString();

        Queue testQueue = QueueBuilder.durable(queueName)
                .deadLetterExchange(RabbitMqConfig.DLX_EXCHANGE)
                .build();
        amqpAdmin.declareQueue(testQueue);
        amqpAdmin.declareBinding(BindingBuilder.bind(testQueue).to(mainEventsExchange).with(routingKey));

        try {
            DomainEventEnvelope envelope = new DomainEventEnvelope(
                    eventId,
                    "TestRetryEvent",
                    "v1",
                    "ORDER",
                    "999",
                    UUID.randomUUID().toString(),
                    null,
                    Instant.now(),
                    objectMapper.createObjectNode().put("attempt", "transient")
            );
            eventPublisher.publish(routingKey, envelope);

            // Attempt 1: throws RetryableEventException -> routes to ecommerce.retry -> q.retry.delay (500ms TTL)
            ProcessOutcome attempt1 = consumeSingleWithProcessor(queueName, consumerName, env -> {
                throw new RetryableEventException("Simulated transient 503");
            });
            assertThat(attempt1).isEqualTo(ProcessOutcome.RETRIED);
            // Inbox insert MUST have been rolled back on attempt 1
            assertThat(domainInboxRepository.existsByConsumerNameAndEventId(consumerName, eventId)).isFalse();

            // Attempt 2: wait for RabbitMQ TTL (500ms) to dead-letter message back to ecommerce.events -> testQueue
            AtomicInteger observedRetryHeader = new AtomicInteger(-1);
            ProcessOutcome attempt2 = awaitCondition(() -> {
                try {
                    return rabbitTemplate.execute(channel -> {
                        GetResponse resp = channel.basicGet(queueName, false);
                        if (resp == null) {
                            return null;
                        }
                        Message springMsg = toSpringMessage(resp);
                        Object retryHeader = springMsg.getMessageProperties().getHeaders()
                                .get(EdaRoutingKeys.HEADER_RETRY_COUNT);
                        if (retryHeader instanceof Number num) {
                            observedRetryHeader.set(num.intValue());
                        }
                        return idempotentEventProcessor.process(consumerName, springMsg, channel, env -> { });
                    });
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            }, 10_000L);

            assertThat(attempt2).isEqualTo(ProcessOutcome.PROCESSED);
            assertThat(observedRetryHeader.get()).isEqualTo(1);
            assertThat(domainInboxRepository.existsByConsumerNameAndEventId(consumerName, eventId)).isTrue();
        } finally {
            amqpAdmin.deleteQueue(queueName);
        }
    }

    @Test
    @DisplayName("E4: Poison-pill malformed JSON and invalid payload route immediately to q.ecommerce.dlq via DLX with zero Inbox entries")
    void e4_poisonPillMessages_RouteImmediatelyToDlq() throws Exception {
        amqpAdmin.purgeQueue(RabbitMqConfig.DLQ_QUEUE);

        // 1. Malformed JSON directly on order.event.completed
        String brokenCorrelation = "poison-json-" + UUID.randomUUID();
        MessageProperties brokenProps = new MessageProperties();
        brokenProps.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        brokenProps.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        brokenProps.setCorrelationId(brokenCorrelation);
        Message brokenMessage = MessageBuilder.withBody("{not-valid-json".getBytes(StandardCharsets.UTF_8))
                .andProperties(brokenProps).build();
        rabbitTemplate.send(RabbitMqConfig.MAIN_EXCHANGE, EdaRoutingKeys.ORDER_COMPLETED_ROUTING_KEY, brokenMessage);

        Message dlqMsg1 = rabbitTemplate.receive(RabbitMqConfig.DLQ_QUEUE, 10_000L);
        assertThat(dlqMsg1).isNotNull();
        assertThat(dlqMsg1.getMessageProperties().getCorrelationId()).isEqualTo(brokenCorrelation);
        assertThat(dlqMsg1.getMessageProperties().getHeaders()).containsKey("x-death");

        // 2. Valid JSON envelope but missing mandatory orderId/userId -> NonRetryableEventException -> DLQ + Inbox rollback
        String invalidEventId = UUID.randomUUID().toString();
        DomainEventEnvelope invalidPayloadEnvelope = new DomainEventEnvelope(
                invalidEventId,
                EdaRoutingKeys.ORDER_COMPLETED_EVENT_TYPE,
                "v1",
                "ORDER",
                "0",
                "poison-payload-" + UUID.randomUUID(),
                null,
                Instant.now(),
                objectMapper.createObjectNode().put("username", "broken-no-ids")
        );
        eventPublisher.publish(EdaRoutingKeys.ORDER_COMPLETED_ROUTING_KEY, invalidPayloadEnvelope);

        Message dlqMsg2 = rabbitTemplate.receive(RabbitMqConfig.DLQ_QUEUE, 10_000L);
        assertThat(dlqMsg2).isNotNull();
        assertThat(dlqMsg2.getMessageProperties().getMessageId()).isEqualTo(invalidEventId);
        assertThat(domainInboxRepository.existsByConsumerNameAndEventId(
                OrderNotificationConsumer.CONSUMER_NAME, invalidEventId)).isFalse();
        assertThat(orderNotificationRepository.countByEventId(invalidEventId)).isZero();
    }

    @Test
    @DisplayName("E5: DomainOutboxPoller recovers PENDING outbox row (fast-path miss) and delivers end-to-end via RabbitMQ")
    void e5_outboxPoller_RecoversPendingEventEndToEnd() throws Exception {
        String eventId = UUID.randomUUID().toString();
        String correlationId = UUID.randomUUID().toString();
        int syntheticOrderId = 97_999;

        OrderCompletedPayload payload = new OrderCompletedPayload(
                syntheticOrderId, 777, "poller_recovery_user", 3, 250.0, Instant.now()
        );
        DomainOutboxEvent pendingRow = domainOutboxRepository.save(DomainOutboxEvent.builder()
                .eventId(eventId)
                .aggregateType("ORDER")
                .aggregateId(String.valueOf(syntheticOrderId))
                .eventType(EdaRoutingKeys.ORDER_COMPLETED_EVENT_TYPE)
                .routingKey(EdaRoutingKeys.ORDER_COMPLETED_ROUTING_KEY)
                .correlationId(correlationId)
                .schemaVersion(EdaRoutingKeys.SCHEMA_VERSION_V1)
                .payload(objectMapper.writeValueAsString(payload))
                .status(DomainOutboxStatus.PENDING)
                .retryCount(0)
                .nextRetryAt(Instant.now().minusSeconds(1))
                .createdAt(Instant.now())
                .build());

        int claimed = domainOutboxPoller.pollOnce();
        assertThat(claimed).isGreaterThanOrEqualTo(1);

        DomainOutboxEvent updated = domainOutboxRepository.findById(pendingRow.getId()).orElseThrow();
        assertThat(updated.getStatus()).isEqualTo(DomainOutboxStatus.PUBLISHED);
        assertThat(updated.getClaimToken()).isNull();

        List<OrderNotification> notifications = awaitCondition(
                () -> {
                    List<OrderNotification> list = orderNotificationRepository.findByOrderIdOrderByIdAsc(syntheticOrderId);
                    return list.isEmpty() ? null : list;
                },
                10_000L
        );
        assertThat(notifications).hasSize(1);
        assertThat(notifications.get(0).getEventId()).isEqualTo(eventId);
    }

    private ProcessOutcome consumeSingleWithProcessor(
            final String queueName,
            final String consumerName,
            final java.util.function.Consumer<DomainEventEnvelope> handler) throws Exception {
        return awaitCondition(() -> rabbitTemplate.execute(channel -> {
            GetResponse resp = channel.basicGet(queueName, false);
            if (resp == null) {
                return null;
            }
            return idempotentEventProcessor.process(consumerName, toSpringMessage(resp), channel, handler);
        }), 10_000L);
    }

    private Message toSpringMessage(final GetResponse resp) {
        MessageProperties props = new MessageProperties();
        props.setDeliveryTag(resp.getEnvelope().getDeliveryTag());
        props.setReceivedRoutingKey(resp.getEnvelope().getRoutingKey());
        props.setReceivedExchange(resp.getEnvelope().getExchange());
        if (resp.getProps() != null) {
            props.setMessageId(resp.getProps().getMessageId());
            props.setCorrelationId(resp.getProps().getCorrelationId());
            props.setContentType(resp.getProps().getContentType());
            if (resp.getProps().getHeaders() != null) {
                resp.getProps().getHeaders().forEach(props::setHeader);
            }
        }
        return MessageBuilder.withBody(resp.getBody()).andProperties(props).build();
    }

    private void awaitQueueEmpty(final String queueName, final long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            var info = amqpAdmin.getQueueInfo(queueName);
            if (info != null && info.getMessageCount() == 0) {
                Thread.sleep(200L);
                return;
            }
            Thread.sleep(100L);
        }
    }

    private <T> T awaitCondition(final java.util.function.Supplier<T> supplier, final long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            T val = supplier.get();
            if (val != null) {
                return val;
            }
            TimeUnit.MILLISECONDS.sleep(100L);
        }
        throw new AssertionError("Condition was not satisfied within " + timeoutMs + " ms");
    }

    private Integer createProductViaApi(
            final String adminToken,
            final String name,
            final int itemCode,
            final int stock,
            final double price) {
        ProductRequestDto req = ProductRequestDto.builder()
                .name(name)
                .itemCode(itemCode)
                .stock(stock)
                .price(price)
                .build();
        ResponseEntity<JsonNode> res = restTemplate.postForEntity(
                "/api/products",
                new HttpEntity<>(req, createAuthHeaders(adminToken)),
                JsonNode.class
        );
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        return res.getBody().get("data").get("id").asInt();
    }
}
