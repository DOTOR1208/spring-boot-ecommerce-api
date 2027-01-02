package com.ecommerce.eda;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.ecommerce.eda.IdempotentEventProcessor.ProcessOutcome;
import com.ecommerce.model.DomainInboxEvent;
import com.ecommerce.repository.DomainInboxRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;

@DisplayName("IdempotentEventProcessor Unit Tests")
class IdempotentEventProcessorTest {

    private DomainInboxRepository inboxRepository;
    private RabbitDomainEventPublisher eventPublisher;
    private ObjectMapper objectMapper;
    private EdaProperties properties;
    private IdempotentEventProcessor processor;
    private Channel channel;

    @BeforeEach
    void setUp() {
        inboxRepository = mock(DomainInboxRepository.class);
        eventPublisher = mock(RabbitDomainEventPublisher.class);
        objectMapper = new ObjectMapper().findAndRegisterModules();
        properties = new EdaProperties();
        properties.setConsumerMaxRetries(3);
        properties.setConsumerRetryDelayMs(500L);

        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());

        processor = new IdempotentEventProcessor(inboxRepository, eventPublisher, objectMapper, properties, txManager);
        channel = mock(Channel.class);
    }

    @Test
    @DisplayName("New valid event persists Inbox, invokes handler, calls manual basicAck after commit, and clears MDC")
    void process_ValidNewEvent_CommitsAndAcks() throws Exception {
        Message msg = buildEnvelopeMessage("evt-100", "corr-100", 7L, 0);
        when(inboxRepository.existsByConsumerNameAndEventId("test-consumer", "evt-100")).thenReturn(false);

        AtomicInteger handlerCalls = new AtomicInteger(0);
        ProcessOutcome outcome = processor.process("test-consumer", msg, channel, env -> {
            assertThat(MDC.get(EdaRoutingKeys.MDC_CORRELATION_ID)).isEqualTo("corr-100");
            handlerCalls.incrementAndGet();
        });

        assertThat(outcome).isEqualTo(ProcessOutcome.PROCESSED);
        assertThat(handlerCalls.get()).isEqualTo(1);
        assertThat(MDC.get(EdaRoutingKeys.MDC_CORRELATION_ID)).isNull();
        verify(inboxRepository).saveAndFlush(any(DomainInboxEvent.class));
        verify(channel).basicAck(7L, false);
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
    }

    @Test
    @DisplayName("Duplicate event already in Inbox skips handler and ACKs cleanly")
    void process_DuplicateEvent_SkipsHandlerAndAcks() throws Exception {
        Message msg = buildEnvelopeMessage("evt-dup", "corr-dup", 8L, 0);
        when(inboxRepository.existsByConsumerNameAndEventId("test-consumer", "evt-dup")).thenReturn(true);

        AtomicInteger handlerCalls = new AtomicInteger(0);
        ProcessOutcome outcome = processor.process("test-consumer", msg, channel, env -> handlerCalls.incrementAndGet());

        assertThat(outcome).isEqualTo(ProcessOutcome.DUPLICATE_SKIPPED);
        assertThat(handlerCalls.get()).isZero();
        verify(inboxRepository, never()).saveAndFlush(any());
        verify(channel).basicAck(8L, false);
    }

    @Test
    @DisplayName("Concurrent duplicate UK race on Inbox deduplicates and ACKs cleanly")
    void process_ConcurrentInboxUkViolation_DeduplicatesAndAcks() throws Exception {
        Message msg = buildEnvelopeMessage("evt-race", "corr-race", 9L, 0);
        when(inboxRepository.existsByConsumerNameAndEventId("test-consumer", "evt-race"))
                .thenReturn(false)
                .thenReturn(true);
        when(inboxRepository.saveAndFlush(any())).thenThrow(new DuplicateKeyException("uk_inbox_consumer_event"));

        ProcessOutcome outcome = processor.process("test-consumer", msg, channel, env -> { });

        assertThat(outcome).isEqualTo(ProcessOutcome.DUPLICATE_SKIPPED);
        verify(channel).basicAck(9L, false);
        verify(eventPublisher, never()).publishToRetryQueue(any(), any(), anyInt(), anyLong(), any());
    }

    @Test
    @DisplayName("Malformed JSON poison pill immediately NACKs to DLQ with zero retry publishes")
    void process_MalformedJson_ImmediatelyDeadLetters() throws Exception {
        MessageProperties props = new MessageProperties();
        props.setDeliveryTag(10L);
        props.setReceivedRoutingKey("order.event.completed");
        Message broken = MessageBuilder.withBody("{invalid-json".getBytes(StandardCharsets.UTF_8))
                .andProperties(props).build();

        ProcessOutcome outcome = processor.process("test-consumer", broken, channel, env -> { });

        assertThat(outcome).isEqualTo(ProcessOutcome.DEAD_LETTERED);
        verify(channel).basicNack(10L, false, false);
        verify(eventPublisher, never()).publishToRetryQueue(any(), any(), anyInt(), anyLong(), any());
    }

    @Test
    @DisplayName("NonRetryableEventException immediately NACKs to DLQ on attempt 1")
    void process_NonRetryableException_ImmediatelyDeadLetters() throws Exception {
        Message msg = buildEnvelopeMessage("evt-poison", "corr-p", 11L, 0);
        when(inboxRepository.existsByConsumerNameAndEventId("test-consumer", "evt-poison")).thenReturn(false);

        ProcessOutcome outcome = processor.process("test-consumer", msg, channel, env -> {
            throw new NonRetryableEventException("Missing orderId");
        });

        assertThat(outcome).isEqualTo(ProcessOutcome.DEAD_LETTERED);
        verify(channel).basicNack(11L, false, false);
        verify(eventPublisher, never()).publishToRetryQueue(any(), any(), anyInt(), anyLong(), any());
    }

    @Test
    @DisplayName("RetryableEventException routes to non-blocking TTL retry queue until maxRetries, then DLQ")
    void process_TransientError_RetriesThenDeadLettersWhenExhausted() throws Exception {
        Message firstAttempt = buildEnvelopeMessage("evt-retry", "corr-r", 12L, 0);
        when(inboxRepository.existsByConsumerNameAndEventId("test-consumer", "evt-retry")).thenReturn(false);

        ProcessOutcome retried = processor.process("test-consumer", firstAttempt, channel, env -> {
            throw new RetryableEventException("Temporary DB lock timeout");
        });

        assertThat(retried).isEqualTo(ProcessOutcome.RETRIED);
        verify(eventPublisher).publishToRetryQueue(
                eq("order.event.completed"), eq(firstAttempt), eq(1), eq(500L), any(String.class));
        verify(channel).basicAck(12L, false);

        Message exhaustedAttempt = buildEnvelopeMessage("evt-retry", "corr-r", 13L, 3);
        ProcessOutcome deadLettered = processor.process("test-consumer", exhaustedAttempt, channel, env -> {
            throw new RetryableEventException("Still failing");
        });

        assertThat(deadLettered).isEqualTo(ProcessOutcome.DEAD_LETTERED);
        verify(channel).basicNack(13L, false, false);
    }

    private Message buildEnvelopeMessage(
            final String eventId,
            final String correlationId,
            final long deliveryTag,
            final int retryCount) throws Exception {
        DomainEventEnvelope envelope = new DomainEventEnvelope(
                eventId,
                "OrderCompletedEvent",
                "v1",
                "ORDER",
                "55",
                correlationId,
                null,
                Instant.now(),
                objectMapper.createObjectNode().put("orderId", 55)
        );
        MessageProperties props = new MessageProperties();
        props.setDeliveryTag(deliveryTag);
        props.setReceivedRoutingKey("order.event.completed");
        if (retryCount > 0) {
            props.setHeader(EdaRoutingKeys.HEADER_RETRY_COUNT, retryCount);
        }
        return MessageBuilder.withBody(objectMapper.writeValueAsBytes(envelope))
                .andProperties(props)
                .build();
    }
}
