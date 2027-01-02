package com.ecommerce.eda;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.ecommerce.model.DomainOutboxEvent;
import com.ecommerce.model.DomainOutboxStatus;
import com.ecommerce.repository.DomainOutboxRepository;
import com.ecommerce.service.DomainOutboxService;
import com.ecommerce.service.impl.DomainOutboxPoller;
import com.fasterxml.jackson.databind.ObjectMapper;

@DisplayName("DomainOutboxPoller Unit Tests")
class DomainOutboxPollerTest {

    private DomainOutboxRepository outboxRepository;
    private DomainOutboxService outboxService;
    private ObjectMapper objectMapper;
    private EdaProperties properties;
    private DomainOutboxPoller poller;
    private Instant fixedNow;

    @BeforeEach
    void setUp() {
        outboxRepository = mock(DomainOutboxRepository.class);
        outboxService = mock(DomainOutboxService.class);
        objectMapper = new ObjectMapper().findAndRegisterModules();
        properties = new EdaProperties();
        properties.setOutboxMaxRetries(3);
        properties.setOutboxBackoffBaseMs(1_000L);
        properties.setOutboxBackoffMaxMs(10_000L);

        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());

        poller = new DomainOutboxPoller(outboxRepository, outboxService, objectMapper, properties, txManager);
        fixedNow = Instant.parse("2027-01-02T10:00:00Z");
        poller.setClock(Clock.fixed(fixedNow, ZoneOffset.UTC));
    }

    @Test
    @DisplayName("pollOnce claims batch, publishes to broker, and marks PUBLISHED fenced by claimToken")
    void pollOnce_Success_MarksPublishedWithClaimToken() {
        DomainOutboxEvent entity = DomainOutboxEvent.builder()
                .id(10L)
                .eventId("evt-10")
                .aggregateType("ORDER")
                .aggregateId("100")
                .eventType("OrderCompletedEvent")
                .routingKey("order.event.completed")
                .correlationId("corr-100")
                .schemaVersion("v1")
                .payload("{\"orderId\":100}")
                .status(DomainOutboxStatus.PENDING)
                .retryCount(0)
                .nextRetryAt(fixedNow)
                .createdAt(fixedNow)
                .build();

        when(outboxRepository.findClaimableBatchForUpdate(eq(fixedNow), anyInt())).thenReturn(List.of(entity));
        when(outboxRepository.markPublishedIfClaimed(eq(10L), eq(DomainOutboxStatus.PROCESSING), any(), eq(DomainOutboxStatus.PUBLISHED), eq(fixedNow)))
                .thenReturn(1);

        int claimed = poller.pollOnce();

        assertThat(claimed).isEqualTo(1);
        assertThat(entity.getClaimToken()).isNotBlank();
        verify(outboxService).dispatchToBroker(eq("order.event.completed"), any(DomainEventEnvelope.class));
        verify(outboxRepository).markPublishedIfClaimed(
                eq(10L),
                eq(DomainOutboxStatus.PROCESSING),
                eq(entity.getClaimToken()),
                eq(DomainOutboxStatus.PUBLISHED),
                eq(fixedNow)
        );
    }

    @Test
    @DisplayName("Broker failure reschedules PENDING with equal-jitter backoff when under maxRetries")
    void pollOnce_BrokerFailure_ReschedulesWithBackoff() {
        DomainOutboxEvent entity = DomainOutboxEvent.builder()
                .id(11L)
                .eventId("evt-11")
                .aggregateType("ORDER")
                .aggregateId("101")
                .eventType("OrderCompletedEvent")
                .routingKey("order.event.completed")
                .correlationId("corr-101")
                .schemaVersion("v1")
                .payload("{\"orderId\":101}")
                .status(DomainOutboxStatus.PENDING)
                .retryCount(0)
                .nextRetryAt(fixedNow)
                .createdAt(fixedNow)
                .build();

        when(outboxRepository.findClaimableBatchForUpdate(eq(fixedNow), anyInt())).thenReturn(List.of(entity));
        doThrow(new DomainEventPublishException("RabbitMQ down"))
                .when(outboxService).dispatchToBroker(any(), any());
        when(outboxRepository.rescheduleIfClaimed(anyLong(), any(), any(), any(), anyInt(), any(), any()))
                .thenReturn(1);

        poller.pollOnce();

        verify(outboxRepository).rescheduleIfClaimed(
                eq(11L),
                eq(DomainOutboxStatus.PROCESSING),
                eq(entity.getClaimToken()),
                eq(DomainOutboxStatus.PENDING),
                eq(1),
                any(Instant.class),
                any(String.class)
        );
    }

    @Test
    @DisplayName("Broker failure at maxRetries moves outbox row to DEAD fenced by claimToken")
    void pollOnce_MaxRetriesReached_MarksDead() {
        DomainOutboxEvent entity = DomainOutboxEvent.builder()
                .id(12L)
                .eventId("evt-12")
                .aggregateType("ORDER")
                .aggregateId("102")
                .eventType("OrderCompletedEvent")
                .routingKey("order.event.completed")
                .correlationId("corr-102")
                .schemaVersion("v1")
                .payload("{\"orderId\":102}")
                .status(DomainOutboxStatus.PENDING)
                .retryCount(2)
                .nextRetryAt(fixedNow)
                .createdAt(fixedNow)
                .build();

        when(outboxRepository.findClaimableBatchForUpdate(eq(fixedNow), anyInt())).thenReturn(List.of(entity));
        doThrow(new DomainEventPublishException("RabbitMQ down permanently"))
                .when(outboxService).dispatchToBroker(any(), any());
        when(outboxRepository.markDeadIfClaimed(anyLong(), any(), any(), any(), anyInt(), any())).thenReturn(1);

        poller.pollOnce();

        verify(outboxRepository).markDeadIfClaimed(
                eq(12L),
                eq(DomainOutboxStatus.PROCESSING),
                eq(entity.getClaimToken()),
                eq(DomainOutboxStatus.DEAD),
                eq(3),
                any(String.class)
        );
    }

    @Test
    @DisplayName("Equal-jitter backoff remains within [cap/2, cap]")
    void computeEqualJitterBackoffMs_WithinExpectedRange() {
        for (int i = 0; i < 30; i++) {
            long d1 = poller.computeEqualJitterBackoffMs(1);
            assertThat(d1).isBetween(500L, 1_000L);

            long d3 = poller.computeEqualJitterBackoffMs(3);
            assertThat(d3).isBetween(2_000L, 4_000L);

            long d10 = poller.computeEqualJitterBackoffMs(10);
            assertThat(d10).isBetween(5_000L, 10_000L);
        }
    }
}
