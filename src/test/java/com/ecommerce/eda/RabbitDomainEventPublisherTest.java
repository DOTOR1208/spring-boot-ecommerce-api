package com.ecommerce.eda;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.connection.CorrelationData.Confirm;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import com.ecommerce.config.RabbitMqConfig;
import com.fasterxml.jackson.databind.ObjectMapper;

@DisplayName("RabbitDomainEventPublisher Unit Tests")
class RabbitDomainEventPublisherTest {

    private RabbitTemplate rabbitTemplate;
    private ObjectMapper objectMapper;
    private EdaProperties properties;
    private RabbitDomainEventPublisher publisher;

    @BeforeEach
    void setUp() {
        rabbitTemplate = mock(RabbitTemplate.class);
        objectMapper = new ObjectMapper().findAndRegisterModules();
        properties = new EdaProperties();
        properties.setPublishConfirmTimeoutMs(2_000L);
        publisher = new RabbitDomainEventPublisher(rabbitTemplate, objectMapper, properties);
    }

    @Test
    @DisplayName("Publish succeeds when broker ACKs confirm and message is not returned")
    void publish_ConfirmedAck_SetsPersistentHeadersAndSucceeds() {
        AtomicReference<Message> captured = new AtomicReference<>();
        doAnswer(inv -> {
            captured.set(inv.getArgument(2));
            CorrelationData cd = inv.getArgument(3);
            cd.getFuture().complete(new Confirm(true, null));
            return null;
        }).when(rabbitTemplate).send(eq(RabbitMqConfig.MAIN_EXCHANGE), eq("order.event.completed"), any(Message.class), any(CorrelationData.class));

        DomainEventEnvelope envelope = new DomainEventEnvelope(
                "evt-1",
                "OrderCompletedEvent",
                "v1",
                "ORDER",
                "42",
                "corr-42",
                null,
                Instant.now(),
                objectMapper.createObjectNode().put("orderId", 42)
        );

        publisher.publish("order.event.completed", envelope);

        Message msg = captured.get();
        assertThat(msg).isNotNull();
        assertThat(msg.getMessageProperties().getDeliveryMode()).isEqualTo(MessageDeliveryMode.PERSISTENT);
        assertThat(msg.getMessageProperties().getMessageId()).isEqualTo("evt-1");
        assertThat(msg.getMessageProperties().getCorrelationId()).isEqualTo("corr-42");
        assertThat(msg.getMessageProperties().getHeaders())
                .containsEntry(EdaRoutingKeys.HEADER_EVENT_TYPE, "OrderCompletedEvent")
                .containsEntry(EdaRoutingKeys.HEADER_SCHEMA_VERSION, "v1");
    }

    @Test
    @DisplayName("Publish throws DomainEventPublishException when broker NACKs confirm")
    void publish_BrokerNack_ThrowsPublishException() {
        doAnswer(inv -> {
            CorrelationData cd = inv.getArgument(3);
            cd.getFuture().complete(new Confirm(false, "disk full"));
            return null;
        }).when(rabbitTemplate).send(any(), any(), any(Message.class), any(CorrelationData.class));

        DomainEventEnvelope envelope = new DomainEventEnvelope(
                "evt-2", "OrderCompletedEvent", "v1", "ORDER", "42", "corr-42", null,
                Instant.now(), objectMapper.createObjectNode()
        );

        assertThatThrownBy(() -> publisher.publish("order.event.completed", envelope))
                .isInstanceOf(DomainEventPublishException.class)
                .hasMessageContaining("NACKed");
    }

    @Test
    @DisplayName("Publish throws DomainEventPublishException when message is returned as unroutable")
    void publish_ReturnedUnroutable_ThrowsPublishException() {
        doAnswer(inv -> {
            Message msg = inv.getArgument(2);
            CorrelationData cd = inv.getArgument(3);
            cd.setReturned(new ReturnedMessage(msg, 312, "NO_ROUTE", RabbitMqConfig.MAIN_EXCHANGE, "bad.route"));
            cd.getFuture().complete(new Confirm(true, null));
            return null;
        }).when(rabbitTemplate).send(any(), any(), any(Message.class), any(CorrelationData.class));

        DomainEventEnvelope envelope = new DomainEventEnvelope(
                "evt-3", "OrderCompletedEvent", "v1", "ORDER", "42", "corr-42", null,
                Instant.now(), objectMapper.createObjectNode()
        );

        assertThatThrownBy(() -> publisher.publish("bad.route", envelope))
                .isInstanceOf(DomainEventPublishException.class)
                .hasMessageContaining("unroutable");
    }

    @Test
    @DisplayName("publishToRetryQueue routes to RETRY_EXCHANGE with incremented x-retry-count and TTL expiration")
    void publishToRetryQueue_SetsRetryHeadersAndExpiration() {
        AtomicReference<Message> captured = new AtomicReference<>();
        doAnswer(inv -> {
            captured.set(inv.getArgument(2));
            CorrelationData cd = inv.getArgument(3);
            cd.getFuture().complete(new Confirm(true, null));
            return null;
        }).when(rabbitTemplate).send(eq(RabbitMqConfig.RETRY_EXCHANGE), eq("order.event.completed"), any(Message.class), any(CorrelationData.class));

        MessageProperties srcProps = new MessageProperties();
        srcProps.setMessageId("evt-9");
        srcProps.setCorrelationId("corr-9");
        Message original = MessageBuilder.withBody("{\"eventId\":\"evt-9\"}".getBytes()).andProperties(srcProps).build();

        publisher.publishToRetryQueue("order.event.completed", original, 2, 1_500L, "Temporary timeout");

        Message retryMsg = captured.get();
        assertThat(retryMsg).isNotNull();
        assertThat(retryMsg.getMessageProperties().getExpiration()).isEqualTo("1500");
        assertThat(retryMsg.getMessageProperties().getHeaders())
                .containsEntry(EdaRoutingKeys.HEADER_RETRY_COUNT, 2)
                .containsEntry(EdaRoutingKeys.HEADER_LAST_ERROR, "Temporary timeout");
    }
}
