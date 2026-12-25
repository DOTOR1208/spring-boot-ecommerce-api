package com.ecommerce.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.ecommerce.metrics.AuthRevocationMetrics;
import com.ecommerce.model.AuthProjectionState;
import com.ecommerce.model.AuthProjectionStateStatus;
import com.ecommerce.model.AuthRevocationOutboxEventType;
import com.ecommerce.model.AuthRevocationOutboxStatus;
import com.ecommerce.model.TokenFamily;
import com.ecommerce.repository.AuthProjectionStateRepository;
import com.ecommerce.repository.AuthRevocationOutboxRepository;
import com.ecommerce.repository.TokenFamilyRepository;
import com.ecommerce.repository.UserRepository;
import com.ecommerce.service.impl.AuthProjectionReconciliationService;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

@ExtendWith(MockitoExtension.class)
class AuthProjectionReconciliationServiceTest {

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
    private TokenBlacklistService tokenBlacklistService;

    @Mock
    private AuthProjectionRecoveryService recoveryService;

    @Mock
    private PlatformTransactionManager transactionManager;

    private SimpleMeterRegistry meterRegistry;
    private AuthRevocationMetrics metrics;
    private AuthProjectionReconciliationService reconciliationService;

    @BeforeEach
    void setUp() {
        this.meterRegistry = new SimpleMeterRegistry();
        this.metrics = new AuthRevocationMetrics(this.meterRegistry);
        this.reconciliationService = new AuthProjectionReconciliationService(
                this.projectionStateRepository,
                this.tokenFamilyRepository,
                this.userRepository,
                this.outboxRepository,
                this.tokenBlacklistService,
                this.recoveryService,
                this.metrics,
                this.transactionManager
        );
    }

    @Test
    @DisplayName("reconcileOnce - Skips immediately when DB projection state is REBUILDING")
    void reconcileOnce_WhenRebuilding_SkipsAudit() {
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        AuthProjectionState rebuilding = AuthProjectionState.builder()
                .id(1).state(AuthProjectionStateStatus.REBUILDING).epoch(2L).updatedAt(NOW).build();
        when(projectionStateRepository.findById(1)).thenReturn(Optional.of(rebuilding));

        assertFalse(reconciliationService.reconcileOnce());
        verify(tokenBlacklistService, never()).getProjectionState();
        verify(recoveryService, never()).runRecovery();
    }

    @Test
    @DisplayName("reconcileOnce - Detects missing revoked-family marker (R9) and triggers full Recovery")
    void reconcileOnce_UnexplainedMissingFamilyKey_TriggersFullRecovery() {
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        AuthProjectionState ready = AuthProjectionState.builder()
                .id(1).state(AuthProjectionStateStatus.READY).epoch(2L).updatedAt(NOW).build();
        when(projectionStateRepository.findById(1)).thenReturn(Optional.of(ready));
        when(tokenBlacklistService.getProjectionState()).thenReturn(Optional.of("READY"));
        when(tokenBlacklistService.getProjectionEpoch()).thenReturn(Optional.of(2L));
        when(tokenBlacklistService.getEffectiveRevocationWindowMillis()).thenReturn(960_000L);
        when(outboxRepository.findTargetKeysByEventTypeAndStatusInAndExpiresAtAfter(
                eq(AuthRevocationOutboxEventType.REVOKE_FAMILY), any(), any()))
                .thenReturn(Set.of());
        TokenFamily missingFamily = TokenFamily.builder()
                .familyId("fam-lost").revoked(true).revokedAt(NOW.minusSeconds(30)).build();
        when(tokenFamilyRepository.findRevokedForProjectionBatch(any(), any(), any()))
                .thenReturn(List.of(missingFamily));
        when(tokenBlacklistService.checkFamiliesPresent(List.of("fam-lost"))).thenReturn(List.of(false));

        assertTrue(reconciliationService.reconcileOnce());
        verify(recoveryService).runRecovery();
        verify(tokenBlacklistService, never()).revokeFamily(any(), any(Long.class));
        assertEquals(1.0, meterRegistry.get("auth.projection.drift.detected.total").counter().count());
    }

    @Test
    @DisplayName("reconcileOnce - Transitions READY -> DEGRADED with epoch fencing when 1..50 unexpired DEAD family rows exist")
    void reconcileOnce_BoundedDeadFamilyRows_TransitionsReadyToDegraded() {
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        AuthProjectionState ready = AuthProjectionState.builder()
                .id(1).state(AuthProjectionStateStatus.READY).epoch(3L).updatedAt(NOW).build();
        when(projectionStateRepository.findById(1)).thenReturn(Optional.of(ready));
        when(projectionStateRepository.findDbCurrentTimestamp()).thenReturn(Timestamp.from(NOW));
        when(tokenBlacklistService.getProjectionState()).thenReturn(Optional.of("READY"));
        when(tokenBlacklistService.getProjectionEpoch()).thenReturn(Optional.of(3L));
        when(tokenBlacklistService.getEffectiveRevocationWindowMillis()).thenReturn(960_000L);
        when(outboxRepository.findTargetKeysByEventTypeAndStatusInAndExpiresAtAfter(any(), any(), any()))
                .thenReturn(Set.of("fam-dead"));
        when(tokenFamilyRepository.findRevokedForProjectionBatch(any(), any(), any())).thenReturn(List.of());
        when(userRepository.findVersionedUsersForProjectionBatch(any(), any(), any())).thenReturn(List.of());
        when(outboxRepository.countByStatusAndEventTypeAndExpiresAtAfter(
                eq(AuthRevocationOutboxStatus.DEAD), eq(AuthRevocationOutboxEventType.REVOKE_FAMILY), any()))
                .thenReturn(2L);
        when(tokenBlacklistService.transitionProjectionState(
                3L, AuthProjectionStateStatus.READY, AuthProjectionStateStatus.DEGRADED))
                .thenReturn(true);
        when(projectionStateRepository.transitionReadyDegradedIfEpochMatches(
                eq(3L), eq(AuthProjectionStateStatus.READY), eq(AuthProjectionStateStatus.DEGRADED), any()))
                .thenReturn(1);

        assertFalse(reconciliationService.reconcileOnce());
        verify(tokenBlacklistService).transitionProjectionState(
                3L, AuthProjectionStateStatus.READY, AuthProjectionStateStatus.DEGRADED);
        verify(projectionStateRepository).transitionReadyDegradedIfEpochMatches(
                eq(3L), eq(AuthProjectionStateStatus.READY), eq(AuthProjectionStateStatus.DEGRADED), any());
        assertEquals(AuthProjectionStateStatus.DEGRADED.getCode(),
                meterRegistry.get("auth.projection.state").gauge().value());
    }

    @Test
    @DisplayName("reconcileOnce - Does not flag false R9 drift for families revoked by logout-all when user min-token-version is synced")
    void reconcileOnce_FamilyCoveredByUserMinTokenVersion_NoFalseDrift() {
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        AuthProjectionState ready = AuthProjectionState.builder()
                .id(1).state(AuthProjectionStateStatus.READY).epoch(4L).updatedAt(NOW).build();
        when(projectionStateRepository.findById(1)).thenReturn(Optional.of(ready));
        when(projectionStateRepository.findDbCurrentTimestamp()).thenReturn(Timestamp.from(NOW));
        when(tokenBlacklistService.getProjectionState()).thenReturn(Optional.of("READY"));
        when(tokenBlacklistService.getProjectionEpoch()).thenReturn(Optional.of(4L));
        when(tokenBlacklistService.getEffectiveRevocationWindowMillis()).thenReturn(960_000L);
        when(outboxRepository.findTargetKeysByEventTypeAndStatusInAndExpiresAtAfter(any(), any(), any()))
                .thenReturn(Set.of());

        com.ecommerce.model.User owner = com.ecommerce.model.User.builder()
                .id(7)
                .tokenVersion(1L)
                .tokenVersionUpdatedAt(NOW.minusSeconds(10))
                .build();
        TokenFamily familyFromLogoutAll = TokenFamily.builder()
                .familyId("fam-from-logout-all")
                .user(owner)
                .revoked(true)
                .revokedAt(NOW.minusSeconds(10))
                .build();

        when(tokenFamilyRepository.findRevokedForProjectionBatch(any(), any(), any()))
                .thenReturn(List.of(familyFromLogoutAll));
        when(userRepository.findVersionedUsersForProjectionBatch(any(), any(), any()))
                .thenReturn(List.of(owner));
        when(tokenBlacklistService.getMinTokenVersions(List.of(7))).thenReturn(List.of(1L));
        when(outboxRepository.countByStatusAndEventTypeAndExpiresAtAfter(
                eq(AuthRevocationOutboxStatus.DEAD), eq(AuthRevocationOutboxEventType.REVOKE_FAMILY), any()))
                .thenReturn(0L);

        assertFalse(reconciliationService.reconcileOnce());
        verify(tokenBlacklistService, never()).checkFamiliesPresent(any());
        verify(recoveryService, never()).runRecovery();
        assertEquals(0.0, meterRegistry.get("auth.projection.drift.detected.total").counter().count());
    }
}
