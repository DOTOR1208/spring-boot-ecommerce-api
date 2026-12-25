package com.ecommerce.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.ecommerce.metrics.AuthRevocationMetrics;
import com.ecommerce.model.AuthProjectionState;
import com.ecommerce.model.AuthProjectionStateStatus;
import com.ecommerce.model.AuthRevocationOutboxEventType;
import com.ecommerce.model.AuthRevocationOutboxStatus;
import com.ecommerce.repository.AuthProjectionStateRepository;
import com.ecommerce.repository.AuthRevocationOutboxRepository;
import com.ecommerce.repository.TokenFamilyRepository;
import com.ecommerce.repository.UserRepository;
import com.ecommerce.service.impl.AuthProjectionRecoveryServiceImpl;
import com.ecommerce.service.impl.AuthRevocationOutboxPoller;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

@ExtendWith(MockitoExtension.class)
class AuthProjectionRecoveryServiceImplTest {

    private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");

    @Mock
    private AuthProjectionStateRepository projectionStateRepository;

    @Mock
    private TokenFamilyRepository tokenFamilyRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private AuthRevocationOutboxRepository outboxRepository;

    @Mock
    private AuthRevocationOutboxPoller outboxPoller;

    @Mock
    private TokenBlacklistService tokenBlacklistService;

    @Mock
    private PlatformTransactionManager transactionManager;

    private SimpleMeterRegistry meterRegistry;
    private AuthRevocationMetrics metrics;
    private AuthProjectionRecoveryServiceImpl recoveryService;

    @BeforeEach
    void setUp() {
        this.meterRegistry = new SimpleMeterRegistry();
        this.metrics = new AuthRevocationMetrics(this.meterRegistry);
        this.recoveryService = new AuthProjectionRecoveryServiceImpl(
                this.projectionStateRepository,
                this.tokenFamilyRepository,
                this.userRepository,
                this.outboxRepository,
                this.outboxPoller,
                this.tokenBlacklistService,
                this.metrics,
                this.transactionManager
        );
        ReflectionTestUtils.setField(this.recoveryService, "barrierRetryDelayMs", 0L);
    }

    @Test
    @DisplayName("runRecovery - Happy path transitions UNINITIALIZED -> REBUILDING -> CUTTING_OVER -> READY")
    void runRecovery_HappyPath_TransitionsThroughCuttingOverToReady() {
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        when(projectionStateRepository.existsById(1)).thenReturn(true);
        when(projectionStateRepository.findDbCurrentTimestamp()).thenReturn(Timestamp.from(NOW));

        AuthProjectionState singleton = AuthProjectionState.initialSingleton(NOW.minusSeconds(60));
        when(projectionStateRepository.findSingletonForUpdate()).thenReturn(Optional.of(singleton));
        when(tokenBlacklistService.startProjectionRecovery(1L)).thenReturn(true);
        when(tokenBlacklistService.getEffectiveRevocationWindowMillis()).thenReturn(960_000L);
        when(tokenFamilyRepository.findRevokedForProjectionBatch(any(), any(), any())).thenReturn(List.of());
        when(userRepository.findVersionedUsersForProjectionBatch(any(), any(), any())).thenReturn(List.of());
        when(projectionStateRepository.renewLeaseIfOwner(eq(1L), any(), eq(AuthProjectionStateStatus.REBUILDING), any(), any()))
                .thenReturn(1);
        when(outboxRepository.countByStatusInAndExpiresAtAfter(any(), any())).thenReturn(0L);
        when(outboxRepository.countByStatusAndEventTypeAndExpiresAtAfter(
                eq(AuthRevocationOutboxStatus.DEAD), eq(AuthRevocationOutboxEventType.REVOKE_FAMILY), any()))
                .thenReturn(0L);
        when(tokenBlacklistService.publishProjectionState(1L, AuthProjectionStateStatus.READY)).thenReturn(true);
        when(projectionStateRepository.finalizeCutoverIfOwner(
                eq(1L), any(), eq(AuthProjectionStateStatus.CUTTING_OVER), eq(AuthProjectionStateStatus.READY), any()))
                .thenReturn(1);

        AuthProjectionStateStatus result = recoveryService.runRecovery();

        assertEquals(AuthProjectionStateStatus.READY, result);
        assertEquals(AuthProjectionStateStatus.CUTTING_OVER, singleton.getState());
        assertEquals(AuthProjectionStateStatus.READY, singleton.getPendingTargetState());
        verify(outboxPoller).drainForRecovery();
        verify(tokenBlacklistService).publishProjectionState(1L, AuthProjectionStateStatus.READY);
        assertEquals(AuthProjectionStateStatus.READY.getCode(),
                meterRegistry.get("auth.projection.state").gauge().value());
        assertEquals(1.0, meterRegistry.get("auth.projection.epoch").gauge().value());
    }

    @Test
    @DisplayName("runRecovery - Transitions to DEGRADED when 1..50 unexpired DEAD REVOKE_FAMILY rows exist")
    void runRecovery_BoundedDeadFamilies_PublishesDegraded() {
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        when(projectionStateRepository.existsById(1)).thenReturn(true);
        when(projectionStateRepository.findDbCurrentTimestamp()).thenReturn(Timestamp.from(NOW));

        AuthProjectionState singleton = AuthProjectionState.initialSingleton(NOW.minusSeconds(60));
        when(projectionStateRepository.findSingletonForUpdate()).thenReturn(Optional.of(singleton));
        when(tokenBlacklistService.startProjectionRecovery(1L)).thenReturn(true);
        when(tokenBlacklistService.getEffectiveRevocationWindowMillis()).thenReturn(960_000L);
        when(tokenFamilyRepository.findRevokedForProjectionBatch(any(), any(), any())).thenReturn(List.of());
        when(userRepository.findVersionedUsersForProjectionBatch(any(), any(), any())).thenReturn(List.of());
        when(projectionStateRepository.renewLeaseIfOwner(eq(1L), any(), eq(AuthProjectionStateStatus.REBUILDING), any(), any()))
                .thenReturn(1);
        when(outboxRepository.countByStatusInAndExpiresAtAfter(any(), any())).thenReturn(0L);
        when(outboxRepository.countByStatusAndEventTypeAndExpiresAtAfter(
                eq(AuthRevocationOutboxStatus.DEAD), eq(AuthRevocationOutboxEventType.REVOKE_FAMILY), any()))
                .thenReturn(3L);
        when(tokenBlacklistService.publishProjectionState(1L, AuthProjectionStateStatus.DEGRADED)).thenReturn(true);
        when(projectionStateRepository.finalizeCutoverIfOwner(
                eq(1L), any(), eq(AuthProjectionStateStatus.CUTTING_OVER), eq(AuthProjectionStateStatus.DEGRADED), any()))
                .thenReturn(1);

        AuthProjectionStateStatus result = recoveryService.runRecovery();

        assertEquals(AuthProjectionStateStatus.DEGRADED, result);
        verify(tokenBlacklistService).publishProjectionState(1L, AuthProjectionStateStatus.DEGRADED);
    }

    @Test
    @DisplayName("runRecovery - Refuses cutover and stays REBUILDING when unexpired DEAD REVOKE_FAMILY exceeds threshold")
    void runRecovery_DeadFamiliesExceedThreshold_RefusesCutover() {
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        when(projectionStateRepository.existsById(1)).thenReturn(true);
        when(projectionStateRepository.findDbCurrentTimestamp()).thenReturn(Timestamp.from(NOW));

        AuthProjectionState singleton = AuthProjectionState.initialSingleton(NOW.minusSeconds(60));
        when(projectionStateRepository.findSingletonForUpdate()).thenReturn(Optional.of(singleton));
        when(projectionStateRepository.findById(1)).thenReturn(Optional.of(singleton));
        when(tokenBlacklistService.startProjectionRecovery(1L)).thenReturn(true);
        when(tokenBlacklistService.getEffectiveRevocationWindowMillis()).thenReturn(960_000L);
        when(tokenFamilyRepository.findRevokedForProjectionBatch(any(), any(), any())).thenReturn(List.of());
        when(userRepository.findVersionedUsersForProjectionBatch(any(), any(), any())).thenReturn(List.of());
        when(projectionStateRepository.renewLeaseIfOwner(eq(1L), any(), eq(AuthProjectionStateStatus.REBUILDING), any(), any()))
                .thenReturn(1);
        when(outboxRepository.countByStatusInAndExpiresAtAfter(any(), any())).thenReturn(0L);
        when(outboxRepository.countByStatusAndEventTypeAndExpiresAtAfter(
                eq(AuthRevocationOutboxStatus.DEAD), eq(AuthRevocationOutboxEventType.REVOKE_FAMILY), any()))
                .thenReturn(51L);

        AuthProjectionStateStatus result = recoveryService.runRecovery();

        assertEquals(AuthProjectionStateStatus.REBUILDING, result);
        verify(tokenBlacklistService, never()).publishProjectionState(anyLong(), any());
        assertEquals(1.0, meterRegistry.get("auth.projection.recovery.failure.total").counter().count());
    }

    @Test
    @DisplayName("runRecovery - Aborts cleanly when Redis START_RECOVERY_LUA rejects superseded epoch")
    void runRecovery_SupersededEpochOnStart_AbortsWithoutSnapshot() {
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        when(projectionStateRepository.existsById(1)).thenReturn(true);
        when(projectionStateRepository.findDbCurrentTimestamp()).thenReturn(Timestamp.from(NOW));

        AuthProjectionState singleton = AuthProjectionState.initialSingleton(NOW.minusSeconds(60));
        when(projectionStateRepository.findSingletonForUpdate()).thenReturn(Optional.of(singleton));
        when(projectionStateRepository.findById(1)).thenReturn(Optional.of(singleton));
        when(tokenBlacklistService.startProjectionRecovery(1L)).thenReturn(false);

        AuthProjectionStateStatus result = recoveryService.runRecovery();

        assertEquals(AuthProjectionStateStatus.REBUILDING, result);
        verify(tokenFamilyRepository, never()).findRevokedForProjectionBatch(any(), any(), any());
        verify(tokenBlacklistService, never()).publishProjectionState(anyLong(), any());
        assertEquals(1.0, meterRegistry.get("auth.projection.recovery.failure.total").counter().count());
    }

    @Test
    @DisplayName("runRecovery - Skips election when another coordinator holds an unexpired REBUILDING lease")
    void runRecovery_ActiveLeaseHeldByOtherCoordinator_SkipsElection() {
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        when(projectionStateRepository.existsById(1)).thenReturn(true);
        when(projectionStateRepository.findDbCurrentTimestamp()).thenReturn(Timestamp.from(NOW));

        AuthProjectionState activeRebuilding = AuthProjectionState.builder()
                .id(1)
                .state(AuthProjectionStateStatus.REBUILDING)
                .epoch(2L)
                .coordinatorId("other-node")
                .leaseUntil(NOW.plusSeconds(20))
                .updatedAt(NOW)
                .build();
        when(projectionStateRepository.findSingletonForUpdate()).thenReturn(Optional.of(activeRebuilding));
        when(projectionStateRepository.findById(1)).thenReturn(Optional.of(activeRebuilding));

        AuthProjectionStateStatus result = recoveryService.runRecovery();

        assertEquals(AuthProjectionStateStatus.REBUILDING, result);
        verify(tokenBlacklistService, never()).startProjectionRecovery(anyLong());
    }
}
