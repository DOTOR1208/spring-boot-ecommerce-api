package com.ecommerce.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.ecommerce.controller.AdminAuthOutboxController;
import com.ecommerce.dto.request.LogoutRequest;
import com.ecommerce.dto.request.SignInRequest;
import com.ecommerce.dto.request.SignUpRequest;
import com.ecommerce.model.AuthProjectionState;
import com.ecommerce.model.AuthProjectionStateStatus;
import com.ecommerce.model.AuthRevocationOutbox;
import com.ecommerce.model.AuthRevocationOutboxEventType;
import com.ecommerce.model.AuthRevocationOutboxStatus;
import com.ecommerce.repository.AuthProjectionStateRepository;
import com.ecommerce.repository.AuthRevocationOutboxRepository;
import com.ecommerce.service.TokenBlacklistService;
import com.ecommerce.service.impl.AuthProjectionReconciliationService;
import com.ecommerce.service.impl.AuthProjectionRecoveryServiceImpl;
import com.ecommerce.service.impl.RedisTokenBlacklistService;
import com.fasterxml.jackson.databind.JsonNode;

import io.micrometer.core.instrument.MeterRegistry;

class AuthProjectionReconciliationIntegrationTest extends BaseIntegrationTest {

    @Autowired
    private AuthProjectionStateRepository projectionStateRepository;

    @Autowired
    private AuthRevocationOutboxRepository outboxRepository;

    @Autowired
    private AuthProjectionRecoveryServiceImpl recoveryService;

    @Autowired
    private AuthProjectionReconciliationService reconciliationService;

    @Autowired
    private TokenBlacklistService tokenBlacklistService;

    @Autowired
    private AdminAuthOutboxController adminAuthOutboxController;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    @Qualifier("authStringRedisTemplate")
    private StringRedisTemplate authRedisTemplate;

    private TransactionTemplate requiresNewTx;

    @BeforeEach
    void resetCleanReadyBaseline() {
        this.requiresNewTx = new TransactionTemplate(this.transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.outboxRepository.deleteAll();
        ReflectionTestUtils.setField(this.adminAuthOutboxController, "lastTriggeredAtMillis", new AtomicLong(0L));

        this.recoveryService.ensureSingletonExists();
        if (!AuthProjectionStateStatus.READY.name().equals(tokenBlacklistService.getProjectionState().orElse(null))
                || tokenBlacklistService.getProjectionEpoch().isEmpty()) {
            resetDbToUninitialized();
            assertThat(this.recoveryService.runRecovery()).isEqualTo(AuthProjectionStateStatus.READY);
        }
    }

    private void resetDbToUninitialized() {
        this.requiresNewTx.executeWithoutResult(status -> {
            AuthProjectionState state = projectionStateRepository.findById(AuthProjectionState.SINGLETON_ID)
                    .orElseGet(() -> AuthProjectionState.initialSingleton(Instant.now()));
            state.setState(AuthProjectionStateStatus.UNINITIALIZED);
            state.setPendingTargetState(null);
            state.setLeaseUntil(null);
            state.setUpdatedAt(Instant.now());
            projectionStateRepository.saveAndFlush(state);
        });
    }

    private JsonNode signUpAndSignIn(final String username) {
        SignUpRequest signUp = SignUpRequest.builder()
                .name("Reconcile " + username)
                .userName(username)
                .email(username + "@example.com")
                .password("Password123!")
                .build();
        assertThat(restTemplate.postForEntity("/api/auth/signup", signUp, JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        SignInRequest signIn = SignInRequest.builder()
                .userName(username)
                .password("Password123!")
                .build();
        ResponseEntity<JsonNode> res = restTemplate.postForEntity("/api/auth/signin", signIn, JsonNode.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        return res.getBody().get("data");
    }

    @Test
    @DisplayName("RC1: Reconciliation transitions READY -> DEGRADED, Admin reconcile restores READY with RBAC/cooldown, >50 DEAD escalates 503")
    void rc1_degradedTransition_AdminReconcileRbacCooldown_AndThresholdEscalation() {
        String adminToken = createAdminAndGetToken("rc1_admin_reconcile");
        JsonNode activeSession = signUpAndSignIn("rc1_active_user");
        String activeToken = activeSession.get("token").asText();

        JsonNode deadSession = signUpAndSignIn("rc1_dead_user");
        String deadToken = deadSession.get("token").asText();
        String deadRt = deadSession.get("refreshToken").asText();
        String deadFid = jwtUtils.parseToken(deadToken).familyId();

        assertThat(restTemplate.exchange("/api/auth/logout", HttpMethod.POST,
                new HttpEntity<>(new LogoutRequest(deadRt), createAuthHeaders(deadToken)), JsonNode.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        authRedisTemplate.delete("auth:revoked-family:" + deadFid);
        this.requiresNewTx.executeWithoutResult(status -> {
            AuthRevocationOutbox row = outboxRepository.findByTargetKeyOrderByIdAsc(deadFid).get(0);
            row.setStatus(AuthRevocationOutboxStatus.DEAD);
            row.setRetryCount(10);
            row.setProcessedAt(null);
            row.setLastError("Simulated persistent Redis write error");
            outboxRepository.saveAndFlush(row);
        });

        // 1 unexpired DEAD family -> Reconciliation transitions READY -> DEGRADED
        assertThat(reconciliationService.reconcileOnce()).isFalse();
        assertThat(authRedisTemplate.opsForValue().get(RedisTokenBlacklistService.PROJECTION_STATE_KEY))
                .isEqualTo("DEGRADED");

        // In DEGRADED mode: revoked family blocked via DB fallback (401), active user allowed (200)
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(deadToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(activeToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // Regular USER calling Admin reconcile gets 403 Forbidden
        assertThat(restTemplate.exchange("/api/admin/auth/outbox/reconcile", HttpMethod.POST,
                new HttpEntity<>(createAuthHeaders(activeToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        // ADMIN calling reconcile requeues DEAD -> restores Redis marker & returns READY (200)
        ResponseEntity<JsonNode> reconcileRes = restTemplate.exchange(
                "/api/admin/auth/outbox/reconcile", HttpMethod.POST,
                new HttpEntity<>(createAuthHeaders(adminToken)), JsonNode.class);
        assertThat(reconcileRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(reconcileRes.getBody().get("data").get("projectionState").asText()).isEqualTo("READY");
        assertThat(authRedisTemplate.hasKey("auth:revoked-family:" + deadFid)).isTrue();

        // Immediate second Admin call hits cooldown -> 429 Too Many Requests
        assertThat(restTemplate.exchange("/api/admin/auth/outbox/reconcile", HttpMethod.POST,
                new HttpEntity<>(createAuthHeaders(adminToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        // > 50 unexpired DEAD REVOKE_FAMILY rows escalate to REBUILDING (503)
        Instant now = Instant.now();
        for (int i = 0; i < 51; i++) {
            outboxRepository.save(AuthRevocationOutbox.builder()
                    .eventType(AuthRevocationOutboxEventType.REVOKE_FAMILY)
                    .targetKey("fam-rc-overflow-" + i + "-" + UUID.randomUUID())
                    .expiresAt(now.plusSeconds(600))
                    .status(AuthRevocationOutboxStatus.DEAD)
                    .retryCount(10)
                    .nextRetryAt(now)
                    .createdAt(now)
                    .build());
        }
        outboxRepository.flush();

        assertThat(reconciliationService.reconcileOnce()).isTrue();
        assertThat(authRedisTemplate.opsForValue().get(RedisTokenBlacklistService.PROJECTION_STATE_KEY))
                .isEqualTo("REBUILDING");
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(activeToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        outboxRepository.deleteAll();
        resetDbToUninitialized();
        assertThat(recoveryService.runRecovery()).isEqualTo(AuthProjectionStateStatus.READY);
    }

    @Test
    @DisplayName("RC2: Audit-Only Drift Detection (R9) detects manually deleted Redis key, triggers full rebuild, and increments drift metric")
    void rc2_driftAuditDetectsSilentKeyLoss_TriggersFullRebuildAndUpdatesDriftMetric() {
        JsonNode session = signUpAndSignIn("rc2_drift_user");
        String token = session.get("token").asText();
        String rt = session.get("refreshToken").asText();
        String fid = jwtUtils.parseToken(token).familyId();

        assertThat(restTemplate.exchange("/api/auth/logout", HttpMethod.POST,
                new HttpEntity<>(new LogoutRequest(rt), createAuthHeaders(token)), JsonNode.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(authRedisTemplate.hasKey("auth:revoked-family:" + fid)).isTrue();

        long epochBefore = tokenBlacklistService.getProjectionEpoch().orElseThrow();
        double driftBefore = meterRegistry.get("auth.projection.drift.detected.total").counter().count();

        // Simulate silent partial Redis key loss (R9)
        authRedisTemplate.delete("auth:revoked-family:" + fid);
        assertThat(authRedisTemplate.hasKey("auth:revoked-family:" + fid)).isFalse();

        assertThat(reconciliationService.reconcileOnce()).isTrue();

        assertThat(meterRegistry.get("auth.projection.drift.detected.total").counter().count())
                .isEqualTo(driftBefore + 1.0);
        assertThat(tokenBlacklistService.getProjectionEpoch().orElseThrow()).isGreaterThan(epochBefore);
        assertThat(authRedisTemplate.hasKey("auth:revoked-family:" + fid)).isTrue();
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(token)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }
}
