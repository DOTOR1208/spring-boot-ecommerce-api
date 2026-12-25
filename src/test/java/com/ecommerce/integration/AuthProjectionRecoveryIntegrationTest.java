package com.ecommerce.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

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
import com.ecommerce.service.impl.AuthProjectionRecoveryServiceImpl;
import com.ecommerce.service.impl.RedisTokenBlacklistService;
import com.fasterxml.jackson.databind.JsonNode;

import io.micrometer.core.instrument.MeterRegistry;

class AuthProjectionRecoveryIntegrationTest extends BaseIntegrationTest {

    @Autowired
    private AuthProjectionStateRepository projectionStateRepository;

    @Autowired
    private AuthRevocationOutboxRepository outboxRepository;

    @Autowired
    private AuthProjectionRecoveryServiceImpl recoveryService;

    @Autowired
    private TokenBlacklistService tokenBlacklistService;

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

    private void flushAuthRedis() {
        authRedisTemplate.execute((org.springframework.data.redis.core.RedisCallback<Void>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
    }

    private JsonNode signUpAndSignIn(final String username) {
        SignUpRequest signUp = SignUpRequest.builder()
                .name("Recovery " + username)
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
    @DisplayName("P1/P2: Redis flush fails closed with 503 + jittered Retry-After (public routes 200), then Recovery rebuilds all revocations")
    void p1p2_redisFlush_FailsClosed503AndRebuildRestoresRevocations() {
        JsonNode activeSession = signUpAndSignIn("p2_active_user");
        String activeToken = activeSession.get("token").asText();

        JsonNode loggedOutSession = signUpAndSignIn("p2_logout_user");
        String loggedOutToken = loggedOutSession.get("token").asText();
        String loggedOutRt = loggedOutSession.get("refreshToken").asText();
        String loggedOutFid = jwtUtils.parseToken(loggedOutToken).familyId();

        JsonNode logoutAllSession = signUpAndSignIn("p2_logoutall_user");
        String logoutAllToken = logoutAllSession.get("token").asText();
        Integer logoutAllUid = jwtUtils.parseToken(logoutAllToken).userId();

        assertThat(restTemplate.exchange("/api/auth/logout", HttpMethod.POST,
                new HttpEntity<>(new LogoutRequest(loggedOutRt), createAuthHeaders(loggedOutToken)), JsonNode.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(restTemplate.exchange("/api/auth/logout-all", HttpMethod.POST,
                new HttpEntity<>(createAuthHeaders(logoutAllToken)), JsonNode.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);

        // Hold an active REBUILDING lease briefly so async trigger cannot immediately race before we assert 503
        flushAuthRedis();
        this.requiresNewTx.executeWithoutResult(status -> {
            AuthProjectionState state = projectionStateRepository.findById(1).orElseThrow();
            state.setState(AuthProjectionStateStatus.REBUILDING);
            state.setCoordinatorId("held-for-503-assertion");
            state.setLeaseUntil(Instant.now().plusSeconds(30));
            projectionStateRepository.saveAndFlush(state);
        });

        ResponseEntity<JsonNode> failClosedRes = restTemplate.exchange(
                "/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(activeToken)), JsonNode.class);
        assertThat(failClosedRes.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        String retryAfter = failClosedRes.getHeaders().getFirst(HttpHeaders.RETRY_AFTER);
        assertThat(retryAfter).isNotNull();
        assertThat(Integer.parseInt(retryAfter)).isBetween(1, 3);

        // Public route MUST still return 200 OK
        assertThat(restTemplate.getForEntity("/api/products", JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // Execute Recovery -> restores READY and both revoked markers
        resetDbToUninitialized();
        assertThat(recoveryService.runRecovery()).isEqualTo(AuthProjectionStateStatus.READY);

        assertThat(authRedisTemplate.opsForValue().get(RedisTokenBlacklistService.PROJECTION_STATE_KEY))
                .isEqualTo("READY");
        assertThat(authRedisTemplate.hasKey("auth:revoked-family:" + loggedOutFid)).isTrue();
        assertThat(authRedisTemplate.opsForValue().get("auth:min-token-version:" + logoutAllUid)).isEqualTo("1");

        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(activeToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(loggedOutToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(logoutAllToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("P3: Lost auth:projection:epoch (while state=READY and keys remain) immediately fails closed 503 and rebuilds cleanly")
    void p3_lostEpochMetadata_FailsClosed503AndRebuilds() {
        JsonNode session = signUpAndSignIn("p3_epoch_user");
        String token = session.get("token").asText();
        long epochBefore = tokenBlacklistService.getProjectionEpoch().orElseThrow();

        this.requiresNewTx.executeWithoutResult(status -> {
            AuthProjectionState state = projectionStateRepository.findById(1).orElseThrow();
            state.setState(AuthProjectionStateStatus.REBUILDING);
            state.setCoordinatorId("held-for-p3");
            state.setLeaseUntil(Instant.now().plusSeconds(30));
            projectionStateRepository.saveAndFlush(state);
        });

        // Delete ONLY auth:projection:epoch (leave state == READY!)
        authRedisTemplate.delete(RedisTokenBlacklistService.PROJECTION_EPOCH_KEY);
        assertThat(authRedisTemplate.opsForValue().get(RedisTokenBlacklistService.PROJECTION_STATE_KEY))
                .isEqualTo("READY");

        ResponseEntity<JsonNode> res = restTemplate.exchange(
                "/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(token)), JsonNode.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        // Stale PUBLISH_STATE_LUA must reject when epoch is nil
        assertThat(tokenBlacklistService.publishProjectionState(epochBefore, AuthProjectionStateStatus.READY))
                .isFalse();

        resetDbToUninitialized();
        assertThat(recoveryService.runRecovery()).isEqualTo(AuthProjectionStateStatus.READY);
        assertThat(tokenBlacklistService.getProjectionEpoch().orElseThrow()).isGreaterThan(epochBefore);
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(token)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("P4: Concurrent revocation after snapshot + Barrier X-lock transitions through CUTTING_OVER without losing revocation")
    void p4_concurrentRevocationAfterSnapshot_CuttingOverBarrierPreservesRevocation() {
        JsonNode raceSession = signUpAndSignIn("p4_race_user");
        String raceAt = raceSession.get("token").asText();
        String raceRt = raceSession.get("refreshToken").asText();
        String raceFid = jwtUtils.parseToken(raceAt).familyId();

        AtomicReference<AuthProjectionStateStatus> observedDbStateBeforePublish = new AtomicReference<>();
        AtomicReference<AuthProjectionStateStatus> observedPendingTarget = new AtomicReference<>();

        AuthProjectionStateStatus finalState = recoveryService.runRecoveryWithHooks(
                () -> {
                    ResponseEntity<JsonNode> logoutRes = restTemplate.exchange(
                            "/api/auth/logout",
                            HttpMethod.POST,
                            new HttpEntity<>(new LogoutRequest(raceRt), createAuthHeaders(null)),
                            JsonNode.class
                    );
                    assertThat(logoutRes.getStatusCode()).isEqualTo(HttpStatus.OK);
                    authRedisTemplate.delete("auth:revoked-family:" + raceFid);
                    this.requiresNewTx.executeWithoutResult(status -> {
                        AuthRevocationOutbox row = outboxRepository.findByTargetKeyOrderByIdAsc(raceFid).get(0);
                        row.setStatus(AuthRevocationOutboxStatus.PENDING);
                        row.setProcessedAt(null);
                        row.setNextRetryAt(Instant.now().plusSeconds(60));
                        outboxRepository.saveAndFlush(row);
                    });
                },
                () -> {
                    AuthProjectionState cutting = projectionStateRepository.findById(1).orElseThrow();
                    observedDbStateBeforePublish.set(cutting.getState());
                    observedPendingTarget.set(cutting.getPendingTargetState());
                }
        );

        assertThat(finalState).isEqualTo(AuthProjectionStateStatus.READY);
        assertThat(observedDbStateBeforePublish.get()).isEqualTo(AuthProjectionStateStatus.CUTTING_OVER);
        assertThat(observedPendingTarget.get()).isEqualTo(AuthProjectionStateStatus.READY);

        AuthProjectionState after = projectionStateRepository.findById(1).orElseThrow();
        assertThat(after.getState()).isEqualTo(AuthProjectionStateStatus.READY);
        assertThat(after.getPendingTargetState()).isNull();

        assertThat(authRedisTemplate.hasKey("auth:revoked-family:" + raceFid)).isTrue();
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(raceAt)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("P5: Epoch fencing rejects stale coordinator START_RECOVERY and PUBLISH_STATE on Redis and finalize on DB")
    void p5_staleCoordinatorFencing_RejectedOnRedisAndDb() {
        long currentEpoch = tokenBlacklistService.getProjectionEpoch().orElseThrow();
        long newerEpoch = currentEpoch + 1L;

        assertThat(tokenBlacklistService.startProjectionRecovery(newerEpoch)).isTrue();
        assertThat(tokenBlacklistService.startProjectionRecovery(currentEpoch)).isFalse();
        assertThat(tokenBlacklistService.publishProjectionState(currentEpoch, AuthProjectionStateStatus.READY))
                .isFalse();
        assertThat(authRedisTemplate.opsForValue().get(RedisTokenBlacklistService.PROJECTION_STATE_KEY))
                .isEqualTo("REBUILDING");

        Integer staleDbFinalize = this.requiresNewTx.execute(status ->
                projectionStateRepository.finalizeCutoverIfOwner(
                        currentEpoch, "stale-coord", AuthProjectionStateStatus.CUTTING_OVER,
                        AuthProjectionStateStatus.READY, Instant.now()));
        assertThat(staleDbFinalize).isZero();

        this.requiresNewTx.executeWithoutResult(status -> {
            AuthProjectionState state = projectionStateRepository.findById(1).orElseThrow();
            state.setEpoch(newerEpoch);
            state.setState(AuthProjectionStateStatus.UNINITIALIZED);
            state.setLeaseUntil(null);
            projectionStateRepository.saveAndFlush(state);
        });
        assertThat(recoveryService.runRecovery()).isEqualTo(AuthProjectionStateStatus.READY);
    }

    @Test
    @DisplayName("P6: Recovery publishes DEGRADED (1..50 DEAD -> DB fallback 401/200), refuses cutover (>50 DEAD -> 503), and updates metrics")
    void p6_recoveryDegradedFallbackAndThresholdEscalation() {
        JsonNode activeSession = signUpAndSignIn("p6_active_user");
        String activeToken = activeSession.get("token").asText();

        JsonNode deadSession = signUpAndSignIn("p6_dead_user");
        String deadToken = deadSession.get("token").asText();
        String deadRt = deadSession.get("refreshToken").asText();
        String deadFid = jwtUtils.parseToken(deadToken).familyId();

        assertThat(restTemplate.exchange("/api/auth/logout", HttpMethod.POST,
                new HttpEntity<>(new LogoutRequest(deadRt), createAuthHeaders(deadToken)), JsonNode.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        this.requiresNewTx.executeWithoutResult(status -> {
            AuthRevocationOutbox row = outboxRepository.findByTargetKeyOrderByIdAsc(deadFid).get(0);
            row.setStatus(AuthRevocationOutboxStatus.DEAD);
            row.setRetryCount(10);
            row.setProcessedAt(null);
            row.setLastError("Simulated persistent Redis write error");
            outboxRepository.saveAndFlush(row);
        });

        // Recovery with 1 unexpired DEAD family -> transitions to DEGRADED
        assertThat(recoveryService.runRecovery()).isEqualTo(AuthProjectionStateStatus.DEGRADED);
        // Remove Redis marker to prove DEGRADED falls back to MySQL token_families
        authRedisTemplate.delete("auth:revoked-family:" + deadFid);

        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(deadToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(activeToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // > 50 unexpired DEAD REVOKE_FAMILY rows -> Recovery refuses cutover and stays REBUILDING (503)
        Instant now = Instant.now();
        for (int i = 0; i < 51; i++) {
            outboxRepository.save(AuthRevocationOutbox.builder()
                    .eventType(AuthRevocationOutboxEventType.REVOKE_FAMILY)
                    .targetKey("fam-overflow-" + i + "-" + UUID.randomUUID())
                    .expiresAt(now.plusSeconds(600))
                    .status(AuthRevocationOutboxStatus.DEAD)
                    .retryCount(10)
                    .nextRetryAt(now)
                    .createdAt(now)
                    .build());
        }
        outboxRepository.flush();

        assertThat(recoveryService.runRecovery()).isEqualTo(AuthProjectionStateStatus.REBUILDING);
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(activeToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        // Clean up and restore READY + verify projection Micrometer meters
        outboxRepository.deleteAll();
        resetDbToUninitialized();
        assertThat(recoveryService.runRecovery()).isEqualTo(AuthProjectionStateStatus.READY);
        assertThat(meterRegistry.get("auth.projection.state").gauge().value())
                .isEqualTo(AuthProjectionStateStatus.READY.getCode());
        assertThat(meterRegistry.get("auth.projection.epoch").gauge().value()).isGreaterThan(0.0);
        assertThat(meterRegistry.find("auth.projection.recovery.failure.total").counter()).isNotNull();
    }
}
