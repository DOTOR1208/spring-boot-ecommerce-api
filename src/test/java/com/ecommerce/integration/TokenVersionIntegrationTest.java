package com.ecommerce.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Date;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.ecommerce.dto.request.LogoutRequest;
import com.ecommerce.dto.request.SignInRequest;
import com.ecommerce.dto.request.SignUpRequest;
import com.ecommerce.model.User;
import com.ecommerce.service.AuthService;
import com.ecommerce.service.TokenBlacklistService;
import com.fasterxml.jackson.databind.JsonNode;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;

@DisplayName("Auth tokenVersion Migration & DB-Redis Sync Integration Tests (TV1-TV7)")
class TokenVersionIntegrationTest extends BaseIntegrationTest {

    @Autowired
    @Qualifier("authStringRedisTemplate")
    private StringRedisTemplate authRedisTemplate;

    @Autowired
    private TokenBlacklistService tokenBlacklistService;

    @Autowired
    private AuthService authService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Value("${jwt.secret}")
    private String jwtSecret;

    @Value("${jwt.duration:900}")
    private long jwtDurationSeconds;

    @Value("${jwt.revocation-ttl-buffer-seconds:60}")
    private long revocationTtlBufferSeconds;

    private JsonNode signUpAndSignIn(final String username) {
        SignUpRequest signUp = SignUpRequest.builder()
                .name("User " + username)
                .userName(username)
                .email(username + "@example.com")
                .password("Password123!")
                .build();
        assertThat(restTemplate.postForEntity("/api/auth/signup", signUp, JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        ResponseEntity<JsonNode> signInRes = restTemplate.postForEntity(
                "/api/auth/signin",
                SignInRequest.builder().userName(username).password("Password123!").build(),
                JsonNode.class
        );
        assertThat(signInRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        return signInRes.getBody().get("data");
    }

    @Test
    @DisplayName("TV1: Immediate logoutAll + re-signIn revokes old AT (tv=0) and accepts new AT (tv=1)")
    void tv1_immediateLogoutAllAndReSignIn_versionBasedRevocationIsDeterministic() {
        String username = "tv1_user";
        JsonNode session1 = signUpAndSignIn(username);
        String oldAt = session1.get("token").asText();
        assertThat(jwtUtils.parseToken(oldAt).tokenVersion()).isZero();

        // Logout all -> increments DB tokenVersion to 1 and syncs Redis after commit
        ResponseEntity<JsonNode> logoutAllRes = restTemplate.postForEntity(
                "/api/auth/logout-all",
                new HttpEntity<>(createAuthHeaders(oldAt)),
                JsonNode.class
        );
        assertThat(logoutAllRes.getStatusCode()).isEqualTo(HttpStatus.OK);

        // Immediately sign in again (even within the same millisecond)
        ResponseEntity<JsonNode> session2Res = restTemplate.postForEntity(
                "/api/auth/signin",
                SignInRequest.builder().userName(username).password("Password123!").build(),
                JsonNode.class
        );
        assertThat(session2Res.getStatusCode()).isEqualTo(HttpStatus.OK);
        String newAt = session2Res.getBody().get("data").get("token").asText();
        assertThat(jwtUtils.parseToken(newAt).tokenVersion()).isEqualTo(1L);

        // Old AT (tv=0) MUST be rejected with 401; new AT (tv=1) MUST succeed with 200
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(oldAt)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(newAt)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        User persisted = userRepository.findByUserName(username).orElseThrow();
        assertThat(persisted.getTokenVersion()).isEqualTo(1L);
        assertThat(authRedisTemplate.opsForValue().get("auth:min-token-version:" + username)).isEqualTo("1");
    }

    @Test
    @DisplayName("TV2: Monotonic Lua SET_MAX_WITH_TTL ignores stale versions and repairs persistent keys (PTTL == -1)")
    void tv2_monotonicLuaScript_ignoresOlderVersionAndRepairsPersistentKey() {
        String username = "tv2_monotonic_user";
        String key = "auth:min-token-version:" + username;
        authRedisTemplate.delete(key);

        // Out-of-order writes: 5 arrives before 2
        tokenBlacklistService.updateMinTokenVersion(username, 5L);
        tokenBlacklistService.updateMinTokenVersion(username, 2L);

        assertThat(authRedisTemplate.opsForValue().get(key)).isEqualTo("5");
        Long ttlMs = authRedisTemplate.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(ttlMs).isNotNull().isGreaterThan(jwtDurationSeconds * 1000L);

        // Simulate persistent key (PTTL == -1) and ensure Lua repairs expiration even on lower incoming version
        authRedisTemplate.persist(key);
        assertThat(authRedisTemplate.getExpire(key, TimeUnit.MILLISECONDS)).isEqualTo(-1L);

        tokenBlacklistService.updateMinTokenVersion(username, 2L);

        assertThat(authRedisTemplate.opsForValue().get(key)).isEqualTo("5");
        Long repairedTtlMs = authRedisTemplate.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(repairedTtlMs).isNotNull().isGreaterThan(0L);
    }

    @Test
    @DisplayName("TV3: DB Defense-in-Depth rejects stale AT even after Auth Redis loses min-token-version key")
    void tv3_dbDefenseInDepth_rejectsStaleTokenWhenRedisKeyIsLost() {
        String username = "tv3_defense_user";
        JsonNode session = signUpAndSignIn(username);
        String oldAt = session.get("token").asText();

        ResponseEntity<JsonNode> logoutAllRes = restTemplate.postForEntity(
                "/api/auth/logout-all",
                new HttpEntity<>(createAuthHeaders(oldAt)),
                JsonNode.class
        );
        assertThat(logoutAllRes.getStatusCode()).isEqualTo(HttpStatus.OK);

        // Simulate Auth Redis losing the revocation key
        String key = "auth:min-token-version:" + username;
        authRedisTemplate.delete(key);
        assertThat(authRedisTemplate.hasKey(key)).isFalse();

        // MySQL User.tokenVersion == 1 MUST still reject oldAt (tv=0) with 401
        ResponseEntity<JsonNode> meRes = restTemplate.exchange(
                "/api/users/me",
                HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(oldAt)),
                JsonNode.class
        );
        assertThat(meRes.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("TV4: AFTER_COMMIT rollback safety prevents phantom Auth Redis writes when DB transaction rolls back")
    void tv4_afterCommitRollbackSafety_preventsPhantomRedisRevocation() {
        String username = "tv4_rollback_user";
        JsonNode session = signUpAndSignIn(username);
        String activeAt = session.get("token").asText();
        String key = "auth:min-token-version:" + username;
        authRedisTemplate.delete(key);

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        txTemplate.executeWithoutResult(status -> {
            authService.logoutAll(username);
            status.setRollbackOnly();
        });

        // DB rolled back -> tokenVersion stays 0 AND Redis MUST NOT have a phantom key
        assertThat(userRepository.findByUserName(username).orElseThrow().getTokenVersion()).isZero();
        assertThat(authRedisTemplate.hasKey(key)).isFalse();

        // Active AT must still work (no phantom revocation)
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(activeAt)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("TV5: restoreUser preserves tokenVersion so pre-delete tokens stay permanently revoked")
    void tv5_restoreUser_preservesTokenVersion() {
        String adminToken = createAdminAndGetToken("admin_tv5");
        String username = "tv5_restore_user";
        JsonNode session = signUpAndSignIn(username);
        String preDeleteAt = session.get("token").asText();
        Integer userId = userRepository.findByUserName(username).orElseThrow().getId();

        // Soft-delete user -> increments tokenVersion to 1
        ResponseEntity<JsonNode> deleteRes = restTemplate.exchange(
                "/api/users/" + userId,
                HttpMethod.DELETE,
                new HttpEntity<>(createAuthHeaders(adminToken)),
                JsonNode.class
        );
        assertThat(deleteRes.getStatusCode()).isEqualTo(HttpStatus.OK);

        // Restore user -> deleted=false, tokenVersion remains 1
        ResponseEntity<JsonNode> restoreRes = restTemplate.exchange(
                "/api/users/" + userId + "/restore",
                HttpMethod.PUT,
                new HttpEntity<>(createAuthHeaders(adminToken)),
                JsonNode.class
        );
        assertThat(restoreRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(userRepository.findById(userId).orElseThrow().getTokenVersion()).isEqualTo(1L);

        // Pre-delete AT (tv=0) MUST remain rejected even after restore (and even if Redis key is absent)
        authRedisTemplate.delete("auth:min-token-version:" + username);
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(preDeleteAt)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        // Fresh login after restore receives tv=1 and works
        ResponseEntity<JsonNode> reLogin = restTemplate.postForEntity(
                "/api/auth/signin",
                SignInRequest.builder().userName(username).password("Password123!").build(),
                JsonNode.class
        );
        assertThat(reLogin.getStatusCode()).isEqualTo(HttpStatus.OK);
        String freshAt = reLogin.getBody().get("data").get("token").asText();
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(freshAt)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("TV6 & TV7: Legacy JWT without 'tv' works at v=0 then fails at v=1; Redis TTL includes clock-skew buffer")
    void tv6AndTv7_legacyJwtBackwardCompatibilityAndBufferedRedisTtl() {
        String username = "tv67_user";
        JsonNode session = signUpAndSignIn(username);
        String rt = session.get("refreshToken").asText();
        String familyId = jwtUtils.parseToken(session.get("token").asText()).familyId();

        // Forge a valid legacy JWT (no 'tv' claim) signed with the real secret
        long now = System.currentTimeMillis();
        String legacyJwt = Jwts.builder()
                .id("legacy-tv67-jti")
                .subject(username)
                .issuedAt(new Date(now))
                .expiration(new Date(now + 60_000L))
                .signWith(Keys.hmacShaKeyFor(Decoders.BASE64.decode(jwtSecret)))
                .compact();

        // Works while DB tokenVersion == 0
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(legacyJwt)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // Logout single session -> verify auth:revoked-family TTL includes clock-skew buffer (> jwtDurationSeconds)
        ResponseEntity<JsonNode> logoutRes = restTemplate.postForEntity(
                "/api/auth/logout",
                new LogoutRequest(rt),
                JsonNode.class
        );
        assertThat(logoutRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        Long familyTtlMs = authRedisTemplate.getExpire("auth:revoked-family:" + familyId, TimeUnit.MILLISECONDS);
        assertThat(familyTtlMs).isNotNull()
                .isGreaterThan(jwtDurationSeconds * 1000L)
                .isLessThanOrEqualTo((jwtDurationSeconds + revocationTtlBufferSeconds) * 1000L);

        // Logout all -> increments tokenVersion to 1 -> legacy JWT (implicit tv=0) is now rejected 401
        assertThat(restTemplate.postForEntity("/api/auth/logout-all",
                new HttpEntity<>(createAuthHeaders(legacyJwt)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(legacyJwt)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        Long versionTtlMs = authRedisTemplate.getExpire("auth:min-token-version:" + username, TimeUnit.MILLISECONDS);
        assertThat(versionTtlMs).isNotNull()
                .isGreaterThan(jwtDurationSeconds * 1000L)
                .isLessThanOrEqualTo((jwtDurationSeconds + revocationTtlBufferSeconds) * 1000L);
    }
}
