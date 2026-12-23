package com.ecommerce.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.ecommerce.dto.request.LogoutRequest;
import com.ecommerce.dto.request.RefreshTokenRequest;
import com.ecommerce.dto.request.SignInRequest;
import com.ecommerce.dto.request.SignUpRequest;
import com.ecommerce.metrics.AuthRevocationMetrics;
import com.ecommerce.model.AuthRevocationOutbox;
import com.ecommerce.model.AuthRevocationOutboxEventType;
import com.ecommerce.model.AuthRevocationOutboxStatus;
import com.ecommerce.model.TokenFamily;
import com.ecommerce.repository.AuthRevocationOutboxRepository;
import com.ecommerce.repository.TokenFamilyRepository;
import com.ecommerce.service.AuthRevocationOutboxService;
import com.ecommerce.service.impl.AuthRevocationOutboxPoller;
import com.ecommerce.service.impl.AuthRevocationOutboxPoller.ClaimedOutboxEvent;
import com.fasterxml.jackson.databind.JsonNode;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class AuthOutboxIntegrationTest extends BaseIntegrationTest {

    @Autowired
    private AuthRevocationOutboxRepository outboxRepository;

    @Autowired
    private AuthRevocationOutboxService outboxService;

    @Autowired
    private AuthRevocationOutboxPoller outboxPoller;

    @Autowired
    private TokenFamilyRepository tokenFamilyRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    @Qualifier("authStringRedisTemplate")
    private StringRedisTemplate authRedisTemplate;

    private TransactionTemplate requiresNewTx;

    @BeforeEach
    void setUpTxAndCleanOutbox() {
        this.requiresNewTx = new TransactionTemplate(this.transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.outboxRepository.deleteAll();
    }

    private JsonNode signUpAndSignIn(final String username) {
        SignUpRequest signUp = SignUpRequest.builder()
                .name("Outbox " + username)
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
    @DisplayName("OB1: Logout and logout-all atomically enqueue outbox events and Fast Path marks them PROCESSED")
    void ob1_logoutAndLogoutAll_FastPathProcessesOutbox() {
        JsonNode session = signUpAndSignIn("ob1_user");
        String accessToken = session.get("token").asText();
        String refreshToken = session.get("refreshToken").asText();
        String fid = jwtUtils.parseToken(accessToken).familyId();
        Integer userId = jwtUtils.parseToken(accessToken).userId();

        // Logout -> REVOKE_FAMILY outbox row created & synced on Fast Path
        ResponseEntity<JsonNode> logoutRes = restTemplate.exchange(
                "/api/auth/logout",
                HttpMethod.POST,
                new HttpEntity<>(new LogoutRequest(refreshToken), createAuthHeaders(accessToken)),
                JsonNode.class
        );
        assertThat(logoutRes.getStatusCode()).isEqualTo(HttpStatus.OK);

        List<AuthRevocationOutbox> familyEvents = outboxRepository.findByTargetKeyOrderByIdAsc(fid);
        assertThat(familyEvents).hasSize(1);
        assertThat(familyEvents.get(0).getEventType()).isEqualTo(AuthRevocationOutboxEventType.REVOKE_FAMILY);
        assertThat(familyEvents.get(0).getStatus()).isEqualTo(AuthRevocationOutboxStatus.PROCESSED);
        assertThat(familyEvents.get(0).getProcessedAt()).isNotNull();
        assertThat(authRedisTemplate.hasKey("auth:revoked-family:" + fid)).isTrue();

        // Sign in again and logout-all -> UPDATE_MIN_TOKEN_VERSION outbox row created & synced on Fast Path
        ResponseEntity<JsonNode> signIn2 = restTemplate.postForEntity(
                "/api/auth/signin",
                SignInRequest.builder().userName("ob1_user").password("Password123!").build(),
                JsonNode.class
        );
        String accessToken2 = signIn2.getBody().get("data").get("token").asText();
        ResponseEntity<JsonNode> logoutAllRes = restTemplate.exchange(
                "/api/auth/logout-all",
                HttpMethod.POST,
                new HttpEntity<>(createAuthHeaders(accessToken2)),
                JsonNode.class
        );
        assertThat(logoutAllRes.getStatusCode()).isEqualTo(HttpStatus.OK);

        List<AuthRevocationOutbox> userEvents = outboxRepository.findByTargetKeyOrderByIdAsc(String.valueOf(userId));
        assertThat(userEvents).hasSize(1);
        assertThat(userEvents.get(0).getEventType()).isEqualTo(AuthRevocationOutboxEventType.UPDATE_MIN_TOKEN_VERSION);
        assertThat(userEvents.get(0).getTargetVersion()).isEqualTo(1L);
        assertThat(userEvents.get(0).getStatus()).isEqualTo(AuthRevocationOutboxStatus.PROCESSED);
        assertThat(authRedisTemplate.opsForValue().get("auth:min-token-version:" + userId)).isEqualTo("1");

        // Micrometer meters registered
        assertThat(meterRegistry.find("auth.outbox.enqueued.total").counters()).isNotEmpty();
        assertThat(meterRegistry.find("auth.redis.write.duration").timers()).isNotEmpty();
    }

    @Test
    @DisplayName("OB2: Rollback safety — rolled-back business TX commits ZERO outbox rows and writes ZERO Redis keys")
    void ob2_businessTransactionRollback_NoOutboxRowAndNoRedisWrite() {
        String rolledBackFamilyId = "fam-rollback-" + UUID.randomUUID();

        assertThatThrownBy(() -> requiresNewTx.executeWithoutResult(status -> {
            outboxService.enqueueFamilyRevocation(rolledBackFamilyId, Instant.now());
            throw new IllegalStateException("Simulated business failure before commit");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(outboxRepository.findByTargetKeyOrderByIdAsc(rolledBackFamilyId)).isEmpty();
        assertThat(authRedisTemplate.hasKey("auth:revoked-family:" + rolledBackFamilyId)).isFalse();
    }

    @Test
    @DisplayName("OB3: Fast Path failure leaves PENDING outbox row and Poller durably delivers marker to Auth Redis")
    void ob3_pendingOutboxEvent_PollerDeliversAndRejectsJwt() {
        JsonNode session = signUpAndSignIn("ob3_poller_user");
        String accessToken = session.get("token").asText();
        String fid = jwtUtils.parseToken(accessToken).familyId();

        // Access token initially works
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(accessToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // Simulate committed DB revocation whose Fast Path failed -> PENDING outbox row exists, Redis has no marker yet
        Instant now = Instant.now();
        AuthRevocationOutbox pending = outboxRepository.saveAndFlush(AuthRevocationOutbox.builder()
                .eventType(AuthRevocationOutboxEventType.REVOKE_FAMILY)
                .targetKey(fid)
                .expiresAt(now.plusSeconds(600))
                .status(AuthRevocationOutboxStatus.PENDING)
                .retryCount(0)
                .nextRetryAt(now.minusSeconds(1))
                .createdAt(now.minusSeconds(2))
                .build());
        assertThat(authRedisTemplate.hasKey("auth:revoked-family:" + fid)).isFalse();

        // Run Poller once
        int claimed = outboxPoller.pollOnce();
        assertThat(claimed).isEqualTo(1);

        AuthRevocationOutbox updated = outboxRepository.findById(pending.getId()).orElseThrow();
        assertThat(updated.getStatus()).isEqualTo(AuthRevocationOutboxStatus.PROCESSED);
        assertThat(updated.getClaimToken()).isNull();
        assertThat(updated.getLeaseUntil()).isNull();
        assertThat(updated.getProcessedAt()).isNotNull();

        // Auth Redis marker is live and JWT is immediately rejected with 401
        assertThat(authRedisTemplate.hasKey("auth:revoked-family:" + fid)).isTrue();
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(accessToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("OB4: Poller crash after Redis write before completion -> expired lease reclaimed & redelivered idempotently")
    void ob4_pollerCrashAfterRedisWrite_LeaseReclaimRedeliversIdempotently() {
        String fid = "fam-crash-" + UUID.randomUUID();
        Instant now = Instant.now();
        AuthRevocationOutbox row = outboxRepository.saveAndFlush(AuthRevocationOutbox.builder()
                .eventType(AuthRevocationOutboxEventType.REVOKE_FAMILY)
                .targetKey(fid)
                .expiresAt(now.plusSeconds(600))
                .status(AuthRevocationOutboxStatus.PENDING)
                .retryCount(0)
                .nextRetryAt(now.minusSeconds(1))
                .createdAt(now.minusSeconds(2))
                .build());

        // Worker A claims batch (commits PROCESSING + claimTokenA)
        List<ClaimedOutboxEvent> workerAClaims = outboxPoller.claimBatch();
        assertThat(workerAClaims).hasSize(1);
        String workerAClaimToken = workerAClaims.get(0).claimToken();

        // Worker A writes Redis successfully, then CRASHES before marking PROCESSED
        outboxService.dispatchToRedis(AuthRevocationOutboxEventType.REVOKE_FAMILY, fid, null, 600_000L);
        assertThat(authRedisTemplate.hasKey("auth:revoked-family:" + fid)).isTrue();

        // Simulate lease expiration in DB
        requiresNewTx.executeWithoutResult(status -> {
            AuthRevocationOutbox stuck = outboxRepository.findById(row.getId()).orElseThrow();
            assertThat(stuck.getStatus()).isEqualTo(AuthRevocationOutboxStatus.PROCESSING);
            assertThat(stuck.getClaimToken()).isEqualTo(workerAClaimToken);
            stuck.setLeaseUntil(Instant.now().minusSeconds(5));
            outboxRepository.saveAndFlush(stuck);
        });

        // Worker B reclaims the expired lease and completes idempotently
        int reclaimed = outboxPoller.pollOnce();
        assertThat(reclaimed).isEqualTo(1);

        AuthRevocationOutbox completed = outboxRepository.findById(row.getId()).orElseThrow();
        assertThat(completed.getStatus()).isEqualTo(AuthRevocationOutboxStatus.PROCESSED);
        assertThat(completed.getClaimToken()).isNull();
        assertThat(authRedisTemplate.hasKey("auth:revoked-family:" + fid)).isTrue();
    }

    @Test
    @DisplayName("OB5: Stale claimToken fencing rejects delayed Worker A completion after Worker B took over lease")
    void ob5_staleClaimToken_RejectedWithoutCorruptingProcessedRow() {
        String fid = "fam-fenced-" + UUID.randomUUID();
        Instant now = Instant.now();
        AuthRevocationOutbox row = outboxRepository.saveAndFlush(AuthRevocationOutbox.builder()
                .eventType(AuthRevocationOutboxEventType.REVOKE_FAMILY)
                .targetKey(fid)
                .expiresAt(now.plusSeconds(600))
                .status(AuthRevocationOutboxStatus.PENDING)
                .retryCount(0)
                .nextRetryAt(now.minusSeconds(1))
                .createdAt(now.minusSeconds(2))
                .build());

        // Worker A claims and pauses
        ClaimedOutboxEvent workerAClaim = outboxPoller.claimBatch().get(0);

        // Lease expires -> Worker B reclaims and completes to PROCESSED
        requiresNewTx.executeWithoutResult(status -> {
            AuthRevocationOutbox stuck = outboxRepository.findById(row.getId()).orElseThrow();
            stuck.setLeaseUntil(Instant.now().minusSeconds(5));
            outboxRepository.saveAndFlush(stuck);
        });
        assertThat(outboxPoller.pollOnce()).isEqualTo(1);
        AuthRevocationOutbox afterWorkerB = outboxRepository.findById(row.getId()).orElseThrow();
        assertThat(afterWorkerB.getStatus()).isEqualTo(AuthRevocationOutboxStatus.PROCESSED);
        Instant workerBProcessedAt = afterWorkerB.getProcessedAt();

        double staleBefore = meterRegistry.get("auth.outbox.stale_claim.total").counter().count();

        // Delayed Worker A wakes up and finishes with its stale claimToken -> fenced DB update affects 0 rows
        outboxPoller.processClaimedEvent(workerAClaim);

        double staleAfter = meterRegistry.get("auth.outbox.stale_claim.total").counter().count();
        assertThat(staleAfter).isEqualTo(staleBefore + 1.0);

        AuthRevocationOutbox afterWorkerA = outboxRepository.findById(row.getId()).orElseThrow();
        assertThat(afterWorkerA.getStatus()).isEqualTo(AuthRevocationOutboxStatus.PROCESSED);
        assertThat(afterWorkerA.getProcessedAt()).isEqualTo(workerBProcessedAt);
    }

    @Test
    @DisplayName("OB6: Unexpired event moves to DEAD DLQ (never EXPIRED); expired event moves to EXPIRED; retention preserves unexpired DEAD")
    void ob6_deadDlqVsExpiredAndSafeRetentionCleanup() {
        Instant now = Instant.now();

        // 1. Unexpired event on final retry -> failing Redis moves it to DEAD (NOT EXPIRED)
        String deadFid = "fam-dlq-" + UUID.randomUUID();
        AuthRevocationOutbox dlqCandidate = outboxRepository.saveAndFlush(AuthRevocationOutbox.builder()
                .eventType(AuthRevocationOutboxEventType.REVOKE_FAMILY)
                .targetKey(deadFid)
                .expiresAt(now.plusSeconds(600))
                .status(AuthRevocationOutboxStatus.PENDING)
                .retryCount(2)
                .nextRetryAt(now.minusSeconds(1))
                .createdAt(now.minus(30, ChronoUnit.DAYS))
                .build());

        AuthRevocationOutboxService failingDispatch = new AuthRevocationOutboxService() {
            @Override
            public void enqueueFamilyRevocation(String familyId, Instant revokedAt) {
            }

            @Override
            public void enqueueUserMinTokenVersion(Integer userId, long newVersion, Instant updatedAt) {
            }

            @Override
            public void dispatchToRedis(AuthRevocationOutboxEventType eventType, String targetKey, Long targetVersion, long ttlMillis) {
                throw new RedisConnectionFailureException("Simulated persistent Auth Redis outage");
            }
        };
        AuthRevocationOutboxPoller failingPoller = new AuthRevocationOutboxPoller(
                outboxRepository,
                failingDispatch,
                new AuthRevocationMetrics(new SimpleMeterRegistry()),
                transactionManager
        );
        ReflectionTestUtils.setField(failingPoller, "maxRetries", 3);

        assertThat(failingPoller.pollOnce()).isEqualTo(1);
        AuthRevocationOutbox deadRow = outboxRepository.findById(dlqCandidate.getId()).orElseThrow();
        assertThat(deadRow.getStatus()).isEqualTo(AuthRevocationOutboxStatus.DEAD);
        assertThat(deadRow.getRetryCount()).isEqualTo(3);
        assertThat(deadRow.getLastError()).contains("RedisConnectionFailureException");
        assertThat(authRedisTemplate.hasKey("auth:revoked-family:" + deadFid)).isFalse();

        // 2. Expired PENDING event -> Poller marks EXPIRED without writing Redis
        String expiredFid = "fam-already-expired-" + UUID.randomUUID();
        AuthRevocationOutbox expiredCandidate = outboxRepository.saveAndFlush(AuthRevocationOutbox.builder()
                .eventType(AuthRevocationOutboxEventType.REVOKE_FAMILY)
                .targetKey(expiredFid)
                .expiresAt(now.minusSeconds(5))
                .status(AuthRevocationOutboxStatus.PENDING)
                .retryCount(0)
                .nextRetryAt(now.minusSeconds(10))
                .createdAt(now.minus(2, ChronoUnit.DAYS))
                .build());

        assertThat(outboxPoller.pollOnce()).isEqualTo(1);
        AuthRevocationOutbox expiredRow = outboxRepository.findById(expiredCandidate.getId()).orElseThrow();
        assertThat(expiredRow.getStatus()).isEqualTo(AuthRevocationOutboxStatus.EXPIRED);
        assertThat(authRedisTemplate.hasKey("auth:revoked-family:" + expiredFid)).isFalse();

        // 3. Seed an aged PROCESSED row and an aged EXPIRED DEAD row for retention cleanup verification
        AuthRevocationOutbox agedProcessed = outboxRepository.saveAndFlush(AuthRevocationOutbox.builder()
                .eventType(AuthRevocationOutboxEventType.REVOKE_FAMILY)
                .targetKey("fam-aged-proc-" + UUID.randomUUID())
                .expiresAt(now.minus(2, ChronoUnit.DAYS))
                .status(AuthRevocationOutboxStatus.PROCESSED)
                .retryCount(0)
                .nextRetryAt(now.minus(2, ChronoUnit.DAYS))
                .createdAt(now.minus(2, ChronoUnit.DAYS))
                .processedAt(now.minus(2, ChronoUnit.DAYS))
                .build());

        AuthRevocationOutbox agedExpiredDead = outboxRepository.saveAndFlush(AuthRevocationOutbox.builder()
                .eventType(AuthRevocationOutboxEventType.REVOKE_FAMILY)
                .targetKey("fam-aged-dead-" + UUID.randomUUID())
                .expiresAt(now.minus(1, ChronoUnit.DAYS))
                .status(AuthRevocationOutboxStatus.DEAD)
                .retryCount(10)
                .nextRetryAt(now.minus(10, ChronoUnit.DAYS))
                .createdAt(now.minus(10, ChronoUnit.DAYS))
                .build());

        // Run retention cleanup: agedProcessed + agedExpiredDead deleted; unexpired deadRow MUST SURVIVE!
        int deleted = outboxPoller.cleanupOldEvents();
        assertThat(deleted).isEqualTo(2);
        assertThat(outboxRepository.findById(agedProcessed.getId())).isEmpty();
        assertThat(outboxRepository.findById(agedExpiredDead.getId())).isEmpty();
        assertThat(outboxRepository.findById(deadRow.getId())).isPresent();
    }

    @Test
    @DisplayName("OB7: Concurrent Refresh vs Logout under Transactional Outbox preserves single-session revocation invariants")
    void ob7_concurrentRefreshVsLogout_UnderTransactionalOutbox() throws Exception {
        JsonNode session = signUpAndSignIn("ob7_race_user");
        String accessToken1 = session.get("token").asText();
        String refreshToken1 = session.get("refreshToken").asText();
        String fid = jwtUtils.parseToken(accessToken1).familyId();

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ResponseEntity<JsonNode>> refreshFuture = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return restTemplate.postForEntity(
                        "/api/auth/refresh",
                        new RefreshTokenRequest(refreshToken1),
                        JsonNode.class
                );
            });
            Future<ResponseEntity<JsonNode>> logoutFuture = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return restTemplate.exchange(
                        "/api/auth/logout",
                        HttpMethod.POST,
                        new HttpEntity<>(new LogoutRequest(refreshToken1), createAuthHeaders(accessToken1)),
                        JsonNode.class
                );
            });

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            ResponseEntity<JsonNode> refreshRes = refreshFuture.get(10, TimeUnit.SECONDS);
            ResponseEntity<JsonNode> logoutRes = logoutFuture.get(10, TimeUnit.SECONDS);

            assertThat(logoutRes.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(refreshRes.getStatusCode()).isIn(HttpStatus.OK, HttpStatus.BAD_REQUEST);

            // Family MUST be revoked in MySQL, Outbox MUST record REVOKE_FAMILY, Redis MUST have marker
            TokenFamily family = tokenFamilyRepository.findById(fid).orElseThrow();
            assertThat(family.isRevoked()).isTrue();
            assertThat(family.getRevokedAt()).isNotNull();

            List<AuthRevocationOutbox> events = outboxRepository.findByTargetKeyOrderByIdAsc(fid);
            assertThat(events).hasSize(1);
            assertThat(events.get(0).getStatus()).isEqualTo(AuthRevocationOutboxStatus.PROCESSED);
            assertThat(authRedisTemplate.hasKey("auth:revoked-family:" + fid)).isTrue();

            // Original access token MUST be rejected
            assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                    new HttpEntity<>(createAuthHeaders(accessToken1)), JsonNode.class).getStatusCode())
                    .isEqualTo(HttpStatus.UNAUTHORIZED);

            // If refresh won before logout locked the family, the newly issued AT2/RT2 MUST also be dead!
            if (refreshRes.getStatusCode() == HttpStatus.OK) {
                String accessToken2 = refreshRes.getBody().get("data").get("token").asText();
                String refreshToken2 = refreshRes.getBody().get("data").get("refreshToken").asText();
                assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                        new HttpEntity<>(createAuthHeaders(accessToken2)), JsonNode.class).getStatusCode())
                        .isEqualTo(HttpStatus.UNAUTHORIZED);
                assertThat(restTemplate.postForEntity("/api/auth/refresh",
                        new RefreshTokenRequest(refreshToken2), JsonNode.class).getStatusCode())
                        .isEqualTo(HttpStatus.BAD_REQUEST);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
