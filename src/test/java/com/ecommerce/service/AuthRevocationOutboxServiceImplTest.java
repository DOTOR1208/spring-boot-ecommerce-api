package com.ecommerce.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.ecommerce.metrics.AuthRevocationMetrics;
import com.ecommerce.model.AuthRevocationOutbox;
import com.ecommerce.model.AuthRevocationOutboxEventType;
import com.ecommerce.model.AuthRevocationOutboxStatus;
import com.ecommerce.repository.AuthRevocationOutboxRepository;
import com.ecommerce.service.impl.AuthRevocationOutboxServiceImpl;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

@ExtendWith(MockitoExtension.class)
class AuthRevocationOutboxServiceImplTest {

    @Mock
    private AuthRevocationOutboxRepository outboxRepository;

    @Mock
    private TokenBlacklistService tokenBlacklistService;

    @Mock
    private PlatformTransactionManager transactionManager;

    private SimpleMeterRegistry meterRegistry;
    private AuthRevocationMetrics metrics;
    private AuthRevocationOutboxServiceImpl outboxService;

    @BeforeEach
    void setUp() {
        this.meterRegistry = new SimpleMeterRegistry();
        this.metrics = new AuthRevocationMetrics(this.meterRegistry);
        this.outboxService = new AuthRevocationOutboxServiceImpl(
                this.outboxRepository,
                this.tokenBlacklistService,
                this.metrics,
                this.transactionManager
        );
    }

    @Test
    @DisplayName("enqueueFamilyRevocation - Saves PENDING event, dispatches Fast Path to Redis, and marks PROCESSED")
    void enqueueFamilyRevocation_FastPathSuccess_MarksProcessed() {
        Instant revokedAt = Instant.now();
        when(this.tokenBlacklistService.getEffectiveRevocationWindowMillis()).thenReturn(960_000L);
        when(this.outboxRepository.save(any(AuthRevocationOutbox.class))).thenAnswer(inv -> {
            AuthRevocationOutbox entity = inv.getArgument(0);
            entity.setId(42L);
            return entity;
        });
        when(this.transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        when(this.outboxRepository.markProcessedFromPending(
                eq(42L),
                eq(AuthRevocationOutboxStatus.PENDING),
                eq(AuthRevocationOutboxStatus.PROCESSED),
                any(Instant.class)))
                .thenReturn(1);

        this.outboxService.enqueueFamilyRevocation("fam-123", revokedAt);

        ArgumentCaptor<AuthRevocationOutbox> captor = ArgumentCaptor.forClass(AuthRevocationOutbox.class);
        verify(this.outboxRepository).save(captor.capture());
        AuthRevocationOutbox saved = captor.getValue();
        assertEquals(AuthRevocationOutboxEventType.REVOKE_FAMILY, saved.getEventType());
        assertEquals("fam-123", saved.getTargetKey());
        assertNull(saved.getTargetVersion());
        assertEquals(AuthRevocationOutboxStatus.PENDING, saved.getStatus());
        assertEquals(revokedAt.plusMillis(960_000L), saved.getExpiresAt());
        assertNotNull(saved.getCreatedAt());

        verify(this.tokenBlacklistService).revokeFamily(eq("fam-123"), anyLong());
        verify(this.outboxRepository).markProcessedFromPending(
                eq(42L),
                eq(AuthRevocationOutboxStatus.PENDING),
                eq(AuthRevocationOutboxStatus.PROCESSED),
                any(Instant.class));

        assertEquals(1.0, this.meterRegistry.get("auth.outbox.enqueued.total")
                .tag("event_type", "REVOKE_FAMILY").counter().count());
        assertEquals(1.0, this.meterRegistry.get("auth.outbox.fastpath.success.total").counter().count());
        assertEquals(1.0, this.meterRegistry.get("auth.outbox.processed.total")
                .tag("path", "fastpath").counter().count());
    }

    @Test
    @DisplayName("enqueueUserMinTokenVersion - Saves PENDING event with userId and version, syncs Redis, marks PROCESSED")
    void enqueueUserMinTokenVersion_FastPathSuccess_MarksProcessed() {
        Instant updatedAt = Instant.now();
        when(this.tokenBlacklistService.getEffectiveRevocationWindowMillis()).thenReturn(960_000L);
        when(this.outboxRepository.save(any(AuthRevocationOutbox.class))).thenAnswer(inv -> {
            AuthRevocationOutbox entity = inv.getArgument(0);
            entity.setId(77L);
            return entity;
        });
        when(this.transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        when(this.outboxRepository.markProcessedFromPending(
                eq(77L),
                eq(AuthRevocationOutboxStatus.PENDING),
                eq(AuthRevocationOutboxStatus.PROCESSED),
                any(Instant.class)))
                .thenReturn(1);

        this.outboxService.enqueueUserMinTokenVersion(9, 5L, updatedAt);

        ArgumentCaptor<AuthRevocationOutbox> captor = ArgumentCaptor.forClass(AuthRevocationOutbox.class);
        verify(this.outboxRepository).save(captor.capture());
        AuthRevocationOutbox saved = captor.getValue();
        assertEquals(AuthRevocationOutboxEventType.UPDATE_MIN_TOKEN_VERSION, saved.getEventType());
        assertEquals("9", saved.getTargetKey());
        assertEquals(5L, saved.getTargetVersion());
        assertEquals(updatedAt.plusMillis(960_000L), saved.getExpiresAt());

        verify(this.tokenBlacklistService).updateMinTokenVersion(eq(9), eq(5L), anyLong());
        verify(this.outboxRepository).markProcessedFromPending(
                eq(77L),
                eq(AuthRevocationOutboxStatus.PENDING),
                eq(AuthRevocationOutboxStatus.PROCESSED),
                any(Instant.class));
    }

    @Test
    @DisplayName("enqueueFamilyRevocation - Leaves event PENDING and records failure metrics when Fast Path Redis fails")
    void enqueueFamilyRevocation_FastPathRedisFailure_LeavesPendingForPoller() {
        when(this.tokenBlacklistService.getEffectiveRevocationWindowMillis()).thenReturn(960_000L);
        when(this.outboxRepository.save(any(AuthRevocationOutbox.class))).thenAnswer(inv -> {
            AuthRevocationOutbox entity = inv.getArgument(0);
            entity.setId(99L);
            return entity;
        });
        doThrow(new RedisConnectionFailureException("Auth Redis unavailable"))
                .when(this.tokenBlacklistService).revokeFamily(eq("fam-fail"), anyLong());

        this.outboxService.enqueueFamilyRevocation("fam-fail", Instant.now());

        verify(this.outboxRepository, never()).markProcessedFromPending(any(), any(), any(), any());
        assertEquals(1.0, this.meterRegistry.get("auth.outbox.fastpath.failure.total").counter().count());
        assertEquals(1.0, this.meterRegistry.get("auth.redis.error.total")
                .tag("operation", "revoke_family").counter().count());
    }

    @Test
    @DisplayName("enqueueFamilyRevocation - Marks EXPIRED without calling Redis when revocation window already elapsed")
    void enqueueFamilyRevocation_AlreadyExpired_MarksExpiredWithoutRedisCall() {
        Instant oldRevokedAt = Instant.now().minusSeconds(1200);
        when(this.tokenBlacklistService.getEffectiveRevocationWindowMillis()).thenReturn(60_000L);
        when(this.outboxRepository.save(any(AuthRevocationOutbox.class))).thenAnswer(inv -> {
            AuthRevocationOutbox entity = inv.getArgument(0);
            entity.setId(101L);
            return entity;
        });
        when(this.transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        when(this.outboxRepository.markExpiredFromPending(
                eq(101L),
                eq(AuthRevocationOutboxStatus.PENDING),
                eq(AuthRevocationOutboxStatus.EXPIRED),
                any(Instant.class)))
                .thenReturn(1);

        this.outboxService.enqueueFamilyRevocation("fam-expired", oldRevokedAt);

        verify(this.tokenBlacklistService, never()).revokeFamily(any(), anyLong());
        verify(this.outboxRepository).markExpiredFromPending(
                eq(101L),
                eq(AuthRevocationOutboxStatus.PENDING),
                eq(AuthRevocationOutboxStatus.EXPIRED),
                any(Instant.class));
        assertEquals(1.0, this.meterRegistry.get("auth.outbox.expired.total").counter().count());
    }
}
