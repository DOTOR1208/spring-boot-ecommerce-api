package com.ecommerce.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.ecommerce.metrics.AuthRevocationMetrics;
import com.ecommerce.model.AuthRevocationOutbox;
import com.ecommerce.model.AuthRevocationOutboxEventType;
import com.ecommerce.model.AuthRevocationOutboxStatus;
import com.ecommerce.repository.AuthRevocationOutboxRepository;
import com.ecommerce.service.impl.AuthRevocationOutboxPoller;
import com.ecommerce.service.impl.AuthRevocationOutboxPoller.ClaimedOutboxEvent;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

@ExtendWith(MockitoExtension.class)
class AuthRevocationOutboxPollerTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-22T12:00:00Z");

    @Mock
    private AuthRevocationOutboxRepository outboxRepository;

    @Mock
    private AuthRevocationOutboxService outboxService;

    @Mock
    private PlatformTransactionManager transactionManager;

    private SimpleMeterRegistry meterRegistry;
    private AuthRevocationMetrics metrics;
    private AuthRevocationOutboxPoller poller;

    @BeforeEach
    void setUp() {
        this.meterRegistry = new SimpleMeterRegistry();
        this.metrics = new AuthRevocationMetrics(this.meterRegistry);
        this.poller = new AuthRevocationOutboxPoller(
                this.outboxRepository,
                this.outboxService,
                this.metrics,
                this.transactionManager
        );
        ReflectionTestUtils.setField(this.poller, "clock", Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
        ReflectionTestUtils.setField(this.poller, "maxRetries", 3);
        ReflectionTestUtils.setField(this.poller, "backoffBaseMs", 2000L);
        ReflectionTestUtils.setField(this.poller, "backoffMaxMs", 60000L);
    }

    @Test
    @DisplayName("pollOnce - Claims batch, dispatches to Redis outside DB TX, marks PROCESSED with claim token")
    void pollOnce_ValidPendingEvent_ClaimsDispatchesAndMarksProcessed() {
        when(this.transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        AuthRevocationOutbox row = AuthRevocationOutbox.builder()
                .id(10L)
                .eventType(AuthRevocationOutboxEventType.REVOKE_FAMILY)
                .targetKey("fam-1")
                .expiresAt(FIXED_NOW.plusSeconds(300))
                .status(AuthRevocationOutboxStatus.PENDING)
                .retryCount(0)
                .nextRetryAt(FIXED_NOW.minusSeconds(1))
                .createdAt(FIXED_NOW.minusSeconds(5))
                .build();
        when(this.outboxRepository.findClaimableBatchForUpdate(eq(FIXED_NOW), eq(50))).thenReturn(List.of(row));
        when(this.outboxRepository.markProcessedIfClaimed(
                eq(10L),
                eq(AuthRevocationOutboxStatus.PROCESSING),
                any(),
                eq(AuthRevocationOutboxStatus.PROCESSED),
                eq(FIXED_NOW)))
                .thenReturn(1);
        when(this.outboxRepository.countByStatusIn(any())).thenReturn(0L);
        when(this.outboxRepository.countByStatusAndExpiresAtAfter(eq(AuthRevocationOutboxStatus.DEAD), eq(FIXED_NOW)))
                .thenReturn(0L);
        when(this.outboxRepository.findOldestCreatedAtByStatusIn(any())).thenReturn(Optional.empty());

        int claimed = this.poller.pollOnce();

        assertEquals(1, claimed);
        assertEquals(AuthRevocationOutboxStatus.PROCESSING, row.getStatus());
        verify(this.outboxRepository).saveAllAndFlush(List.of(row));
        verify(this.outboxService).dispatchToRedis(
                AuthRevocationOutboxEventType.REVOKE_FAMILY, "fam-1", null, 300_000L);
        verify(this.outboxRepository).markProcessedIfClaimed(
                eq(10L),
                eq(AuthRevocationOutboxStatus.PROCESSING),
                eq(row.getClaimToken()),
                eq(AuthRevocationOutboxStatus.PROCESSED),
                eq(FIXED_NOW));
        assertEquals(1.0, this.meterRegistry.get("auth.outbox.processed.total")
                .tag("path", "poller").counter().count());
    }

    @Test
    @DisplayName("processClaimedEvent - Marks EXPIRED without calling Redis when now >= expiresAt")
    void processClaimedEvent_ExpiredEvent_MarksExpiredWithoutRedisWrite() {
        when(this.transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        when(this.outboxRepository.markExpiredIfClaimed(
                eq(11L),
                eq(AuthRevocationOutboxStatus.PROCESSING),
                eq("claim-1"),
                eq(AuthRevocationOutboxStatus.EXPIRED),
                eq(FIXED_NOW)))
                .thenReturn(1);

        ClaimedOutboxEvent expired = new ClaimedOutboxEvent(
                11L, AuthRevocationOutboxEventType.REVOKE_FAMILY, "fam-exp", null,
                FIXED_NOW.minusSeconds(1), 2, "claim-1");

        this.poller.processClaimedEvent(expired);

        verify(this.outboxService, never()).dispatchToRedis(any(), any(), any(), anyLong());
        verify(this.outboxRepository).markExpiredIfClaimed(
                11L, AuthRevocationOutboxStatus.PROCESSING, "claim-1",
                AuthRevocationOutboxStatus.EXPIRED, FIXED_NOW);
        assertEquals(1.0, this.meterRegistry.get("auth.outbox.expired.total").counter().count());
    }

    @Test
    @DisplayName("processClaimedEvent - Reschedules PENDING with Equal Jitter backoff when Redis fails before maxRetries")
    void processClaimedEvent_RedisFailureBeforeMaxRetries_ReschedulesWithBackoff() {
        when(this.transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        doThrow(new RedisConnectionFailureException("Connection refused"))
                .when(this.outboxService).dispatchToRedis(any(), any(), any(), anyLong());
        when(this.outboxRepository.rescheduleIfClaimed(
                eq(12L),
                eq(AuthRevocationOutboxStatus.PROCESSING),
                eq("claim-2"),
                eq(AuthRevocationOutboxStatus.PENDING),
                eq(1),
                any(Instant.class),
                any()))
                .thenReturn(1);

        ClaimedOutboxEvent event = new ClaimedOutboxEvent(
                12L, AuthRevocationOutboxEventType.UPDATE_MIN_TOKEN_VERSION, "7", 3L,
                FIXED_NOW.plusSeconds(600), 0, "claim-2");

        this.poller.processClaimedEvent(event);

        ArgumentCaptor<Instant> retryAtCaptor = ArgumentCaptor.forClass(Instant.class);
        verify(this.outboxRepository).rescheduleIfClaimed(
                eq(12L),
                eq(AuthRevocationOutboxStatus.PROCESSING),
                eq("claim-2"),
                eq(AuthRevocationOutboxStatus.PENDING),
                eq(1),
                retryAtCaptor.capture(),
                any());
        Instant nextRetryAt = retryAtCaptor.getValue();
        // retryCount=1 -> base=2000ms -> equal jitter in [1000ms, 2000ms]
        assertTrue(!nextRetryAt.isBefore(FIXED_NOW.plusMillis(1000L)));
        assertTrue(!nextRetryAt.isAfter(FIXED_NOW.plusMillis(2000L)));
        assertEquals(1.0, this.meterRegistry.get("auth.outbox.retry.total").counter().count());
    }

    @Test
    @DisplayName("processClaimedEvent - Moves unexpired event to DEAD DLQ when retryCount reaches maxRetries")
    void processClaimedEvent_ReachesMaxRetriesWhileUnexpired_MarksDead() {
        when(this.transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        doThrow(new RedisConnectionFailureException("Redis down"))
                .when(this.outboxService).dispatchToRedis(any(), any(), any(), anyLong());
        when(this.outboxRepository.markDeadIfClaimed(
                eq(13L),
                eq(AuthRevocationOutboxStatus.PROCESSING),
                eq("claim-3"),
                eq(AuthRevocationOutboxStatus.DEAD),
                eq(3),
                any()))
                .thenReturn(1);

        ClaimedOutboxEvent event = new ClaimedOutboxEvent(
                13L, AuthRevocationOutboxEventType.REVOKE_FAMILY, "fam-dead", null,
                FIXED_NOW.plusSeconds(600), 2, "claim-3");

        this.poller.processClaimedEvent(event);

        verify(this.outboxRepository).markDeadIfClaimed(
                eq(13L),
                eq(AuthRevocationOutboxStatus.PROCESSING),
                eq("claim-3"),
                eq(AuthRevocationOutboxStatus.DEAD),
                eq(3),
                any());
        verify(this.outboxRepository, never()).markExpiredIfClaimed(any(), any(), any(), any(), any());
        assertEquals(1.0, this.meterRegistry.get("auth.outbox.dead.total").counter().count());
    }

    @Test
    @DisplayName("processClaimedEvent - Records stale_claim metric when fenced DB completion affects 0 rows")
    void processClaimedEvent_StaleClaimToken_RecordsStaleClaimMetric() {
        when(this.transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        when(this.outboxRepository.markProcessedIfClaimed(
                eq(14L),
                eq(AuthRevocationOutboxStatus.PROCESSING),
                eq("stale-claim"),
                eq(AuthRevocationOutboxStatus.PROCESSED),
                eq(FIXED_NOW)))
                .thenReturn(0);

        ClaimedOutboxEvent event = new ClaimedOutboxEvent(
                14L, AuthRevocationOutboxEventType.REVOKE_FAMILY, "fam-stale", null,
                FIXED_NOW.plusSeconds(600), 0, "stale-claim");

        this.poller.processClaimedEvent(event);

        assertEquals(1.0, this.meterRegistry.get("auth.outbox.stale_claim.total").counter().count());
    }

    @Test
    @DisplayName("computeEqualJitterBackoffMs - Strictly respects [base/2, base] bounds and caps at backoffMaxMs")
    void computeEqualJitterBackoffMs_BoundsAndCap() {
        for (int i = 0; i < 50; i++) {
            long r1 = this.poller.computeEqualJitterBackoffMs(1);
            assertTrue(r1 >= 1000L && r1 <= 2000L, "retry 1 out of range: " + r1);

            long r2 = this.poller.computeEqualJitterBackoffMs(2);
            assertTrue(r2 >= 2000L && r2 <= 4000L, "retry 2 out of range: " + r2);

            long r3 = this.poller.computeEqualJitterBackoffMs(3);
            assertTrue(r3 >= 4000L && r3 <= 8000L, "retry 3 out of range: " + r3);

            long rHigh = this.poller.computeEqualJitterBackoffMs(50);
            assertTrue(rHigh >= 30_000L && rHigh <= 60_000L, "capped retry out of range: " + rHigh);
        }
    }

    @Test
    @DisplayName("cleanupOldEvents - Deletes aged terminal rows and aged expired DEAD rows only")
    void cleanupOldEvents_DeletesOnlyAgedTerminalAndExpiredDead() {
        when(this.transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        when(this.outboxRepository.deleteTerminalOlderThan(any(), any(Instant.class))).thenReturn(4);
        when(this.outboxRepository.deleteExpiredDeadOlderThan(
                eq(AuthRevocationOutboxStatus.DEAD), eq(FIXED_NOW), any(Instant.class)))
                .thenReturn(1);

        int deleted = this.poller.cleanupOldEvents();

        assertEquals(5, deleted);
        verify(this.outboxRepository).deleteTerminalOlderThan(any(), eq(FIXED_NOW.minusSeconds(24 * 3600L)));
        verify(this.outboxRepository).deleteExpiredDeadOlderThan(
                eq(AuthRevocationOutboxStatus.DEAD),
                eq(FIXED_NOW),
                eq(FIXED_NOW.minusSeconds(7 * 24 * 3600L)));
    }
}
