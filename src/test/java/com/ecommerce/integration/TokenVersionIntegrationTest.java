package com.ecommerce.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Date;
import java.util.UUID;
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
import com.ecommerce.dto.request.UserRequestDto;
import com.ecommerce.model.TokenFamily;
import com.ecommerce.model.User;
import com.ecommerce.repository.TokenFamilyRepository;
import com.ecommerce.service.AuthService;
import com.ecommerce.service.TokenBlacklistService;
import com.fasterxml.jackson.databind.JsonNode;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;

@DisplayName("PR 1 Strict JWT, UserId Keying, Timestamps, Monotonic TTL & Actuator Integration Tests")
class TokenVersionIntegrationTest extends BaseIntegrationTest {

    @Autowired
    @Qualifier("authStringRedisTemplate")
    private StringRedisTemplate authRedisTemplate;

    @Autowired
    private TokenBlacklistService tokenBlacklistService;

    @Autowired
    private TokenFamilyRepository tokenFamilyRepository;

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
    @DisplayName("TV1: logoutAll updates userId Redis key, sets DB timestamps (tokenVersionUpdatedAt & revokedAt), and blocks old AT")
    void tv1_immediateLogoutAllAndReSignIn_versionBasedRevocationAndTimestamps() {
        String username = "tv1_user";
        JsonNode session1 = signUpAndSignIn(username);
        String oldAt = session1.get("token").asText();
        var oldPayload = jwtUtils.parseToken(oldAt);
        Integer userId = oldPayload.userId();
        String familyId = oldPayload.familyId();
        assertThat(oldPayload.tokenVersion()).isZero();

        ResponseEntity<JsonNode> logoutAllRes = restTemplate.postForEntity(
                "/api/auth/logout-all",
                new HttpEntity<>(createAuthHeaders(oldAt)),
                JsonNode.class
        );
        assertThat(logoutAllRes.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<JsonNode> session2Res = restTemplate.postForEntity(
                "/api/auth/signin",
                SignInRequest.builder().userName(username).password("Password123!").build(),
                JsonNode.class
        );
        assertThat(session2Res.getStatusCode()).isEqualTo(HttpStatus.OK);
        String newAt = session2Res.getBody().get("data").get("token").asText();
        assertThat(jwtUtils.parseToken(newAt).tokenVersion()).isEqualTo(1L);

        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(oldAt)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(newAt)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        User persisted = userRepository.findById(userId).orElseThrow();
        assertThat(persisted.getTokenVersion()).isEqualTo(1L);
        assertThat(persisted.getTokenVersionUpdatedAt()).isNotNull();

        TokenFamily revokedFamily = tokenFamilyRepository.findById(familyId).orElseThrow();
        assertThat(revokedFamily.isRevoked()).isTrue();
        assertThat(revokedFamily.getRevokedAt()).isNotNull();

        assertThat(authRedisTemplate.opsForValue().get("auth:min-token-version:" + userId)).isEqualTo("1");
    }

    @Test
    @DisplayName("TV2: Monotonic Lua scripts preserve max version/TTL and repair persistent keys (PTTL == -1)")
    void tv2_monotonicLuaScripts_preserveMaxVersionAndNeverShortenTtl() {
        int syntheticUserId = 990_001;
        String userKey = "auth:min-token-version:" + syntheticUserId;
        String familyId = "tv2-monotonic-family";
        String familyKey = "auth:revoked-family:" + familyId;
        authRedisTemplate.delete(userKey);
        authRedisTemplate.delete(familyKey);

        // User version: 5 arrives before 2; TTL must not shrink when smaller TTL arrives
        tokenBlacklistService.updateMinTokenVersion(syntheticUserId, 5L, 960_000L);
        tokenBlacklistService.updateMinTokenVersion(syntheticUserId, 2L, 10_000L);

        assertThat(authRedisTemplate.opsForValue().get(userKey)).isEqualTo("5");
        assertThat(authRedisTemplate.getExpire(userKey, TimeUnit.MILLISECONDS)).isGreaterThan(900_000L);

        // Persistent key repair (PTTL == -1)
        authRedisTemplate.persist(userKey);
        assertThat(authRedisTemplate.getExpire(userKey, TimeUnit.MILLISECONDS)).isEqualTo(-1L);
        tokenBlacklistService.updateMinTokenVersion(syntheticUserId, 2L, 960_000L);
        assertThat(authRedisTemplate.opsForValue().get(userKey)).isEqualTo("5");
        assertThat(authRedisTemplate.getExpire(userKey, TimeUnit.MILLISECONDS)).isGreaterThan(900_000L);

        // Family revocation TTL monotonicity: shorter TTL must NEVER shorten existing TTL
        tokenBlacklistService.revokeFamily(familyId, 960_000L);
        tokenBlacklistService.revokeFamily(familyId, 5_000L);
        assertThat(authRedisTemplate.getExpire(familyKey, TimeUnit.MILLISECONDS)).isGreaterThan(900_000L);
    }

    @Test
    @DisplayName("TV3: DB strong consistency rejects stale AT even after Auth Redis loses min-token-version key")
    void tv3_dbStrongConsistency_rejectsStaleTokenWhenRedisKeyIsLost() {
        String username = "tv3_defense_user";
        JsonNode session = signUpAndSignIn(username);
        String oldAt = session.get("token").asText();
        Integer userId = jwtUtils.parseToken(oldAt).userId();

        assertThat(restTemplate.postForEntity("/api/auth/logout-all",
                new HttpEntity<>(createAuthHeaders(oldAt)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        String key = "auth:min-token-version:" + userId;
        authRedisTemplate.delete(key);
        assertThat(authRedisTemplate.hasKey(key)).isFalse();

        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(oldAt)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("TV4: AFTER_COMMIT rollback safety prevents phantom Auth Redis writes when DB transaction rolls back")
    void tv4_afterCommitRollbackSafety_preventsPhantomRedisRevocation() {
        String username = "tv4_rollback_user";
        JsonNode session = signUpAndSignIn(username);
        String activeAt = session.get("token").asText();
        Integer userId = jwtUtils.parseToken(activeAt).userId();
        String key = "auth:min-token-version:" + userId;
        authRedisTemplate.delete(key);

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        txTemplate.executeWithoutResult(status -> {
            authService.logoutAll(username);
            status.setRollbackOnly();
        });

        assertThat(userRepository.findById(userId).orElseThrow().getTokenVersion()).isZero();
        assertThat(authRedisTemplate.hasKey(key)).isFalse();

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
        Integer userId = jwtUtils.parseToken(preDeleteAt).userId();

        assertThat(restTemplate.exchange("/api/users/" + userId, HttpMethod.DELETE,
                new HttpEntity<>(createAuthHeaders(adminToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        assertThat(restTemplate.exchange("/api/users/" + userId + "/restore", HttpMethod.PUT,
                new HttpEntity<>(createAuthHeaders(adminToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(userRepository.findById(userId).orElseThrow().getTokenVersion()).isEqualTo(1L);

        authRedisTemplate.delete("auth:min-token-version:" + userId);
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(preDeleteAt)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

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
    @DisplayName("TV6: Strict JWT validation rejects tokens missing uid/fid/tv/jti or carrying impossible future tv with 401")
    void tv6_strictJwtClaims_rejectsMissingMandatoryClaimsAndFutureTv() {
        String username = "tv6_strict_user";
        JsonNode session = signUpAndSignIn(username);
        var validPayload = jwtUtils.parseToken(session.get("token").asText());
        Integer userId = validPayload.userId();
        String fid = validPayload.familyId();
        String rt = session.get("refreshToken").asText();

        long now = System.currentTimeMillis();
        var key = Keys.hmacShaKeyFor(Decoders.BASE64.decode(jwtSecret));
        Date iat = new Date(now);
        Date exp = new Date(now + 60_000L);

        String missingUid = Jwts.builder().id(UUID.randomUUID().toString()).subject(username)
                .claim("fid", fid).claim("tv", 0).issuedAt(iat).expiration(exp).signWith(key).compact();
        String missingFid = Jwts.builder().id(UUID.randomUUID().toString()).subject(username)
                .claim("uid", userId).claim("tv", 0).issuedAt(iat).expiration(exp).signWith(key).compact();
        String missingTv = Jwts.builder().id(UUID.randomUUID().toString()).subject(username)
                .claim("uid", userId).claim("fid", fid).issuedAt(iat).expiration(exp).signWith(key).compact();
        String futureTv = Jwts.builder().id(UUID.randomUUID().toString()).subject(username)
                .claim("uid", userId).claim("fid", fid).claim("tv", 99).issuedAt(iat).expiration(exp).signWith(key).compact();

        for (String badToken : new String[]{missingUid, missingFid, missingTv, futureTv}) {
            assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                    new HttpEntity<>(createAuthHeaders(badToken)), JsonNode.class).getStatusCode())
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
        }

        // Single-session logout sets revokedAt and buffered TTL on Redis
        assertThat(restTemplate.postForEntity("/api/auth/logout", new LogoutRequest(rt), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(tokenFamilyRepository.findById(fid).orElseThrow().getRevokedAt()).isNotNull();
        Long familyTtlMs = authRedisTemplate.getExpire("auth:revoked-family:" + fid, TimeUnit.MILLISECONDS);
        assertThat(familyTtlMs).isNotNull()
                .isGreaterThan(jwtDurationSeconds * 1000L)
                .isLessThanOrEqualTo((jwtDurationSeconds + revocationTtlBufferSeconds) * 1000L);
    }

    @Test
    @DisplayName("OR9: Mutable username rename does not cause Redis key collision because min-token-version is keyed by userId")
    void or9_usernameRenameAndReuse_noRedisKeyCollisionWithUserIdKeying() {
        String adminToken = createAdminAndGetToken("admin_or9");

        // 1. User A signs up as "or9_alice"
        JsonNode aliceSession = signUpAndSignIn("or9_alice");
        String aliceToken = aliceSession.get("token").asText();
        Integer aliceId = jwtUtils.parseToken(aliceToken).userId();

        // 2. Rename User A from "or9_alice" -> "or9_alice_renamed"
        UserRequestDto renameReq = UserRequestDto.builder()
                .name("Alice Renamed")
                .userName("or9_alice_renamed")
                .email("or9_alice_renamed@example.com")
                .build();
        assertThat(restTemplate.exchange("/api/users/" + aliceId, HttpMethod.PUT,
                new HttpEntity<>(renameReq, createAuthHeaders(adminToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // 3. New User B registers using the freed username "or9_alice" (tv=0)
        JsonNode newAliceSession = signUpAndSignIn("or9_alice");
        String newAliceToken = newAliceSession.get("token").asText();
        Integer newAliceId = jwtUtils.parseToken(newAliceToken).userId();
        assertThat(newAliceId).isNotEqualTo(aliceId);

        // 4. Revoke User A (via admin delete) -> writes auth:min-token-version:{aliceId} ONLY
        assertThat(restTemplate.exchange("/api/users/" + aliceId, HttpMethod.DELETE,
                new HttpEntity<>(createAuthHeaders(adminToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // 5. User B ("or9_alice", tv=0) MUST remain 100% unaffected!
        assertThat(authRedisTemplate.hasKey("auth:min-token-version:" + aliceId)).isTrue();
        assertThat(authRedisTemplate.hasKey("auth:min-token-version:" + newAliceId)).isFalse();
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(newAliceToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("Actuator security: liveness/readiness probes are public while /actuator/metrics requires ROLE_ADMIN")
    void actuatorEndpoints_ProbesPublicAndMetricsAdminOnly() {
        assertThat(restTemplate.getForEntity("/actuator/health/liveness", JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(restTemplate.getForEntity("/actuator/health/readiness", JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // Anonymous cannot access /actuator/metrics
        assertThat(restTemplate.getForEntity("/actuator/metrics", JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        // Regular USER gets 403 Forbidden
        String userToken = createUserAndGetToken("actuator_regular_user");
        assertThat(restTemplate.exchange("/actuator/metrics", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(userToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        // ADMIN gets 200 OK
        String adminToken = createAdminAndGetToken("actuator_admin_user");
        assertThat(restTemplate.exchange("/actuator/metrics", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(adminToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }
}
