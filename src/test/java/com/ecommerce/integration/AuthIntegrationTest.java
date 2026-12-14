package com.ecommerce.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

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

import com.ecommerce.dto.request.ChangePasswordRequest;
import com.ecommerce.dto.request.LogoutRequest;
import com.ecommerce.dto.request.RefreshTokenRequest;
import com.ecommerce.dto.request.SignInRequest;
import com.ecommerce.dto.request.SignUpRequest;
import com.ecommerce.model.User;
import com.fasterxml.jackson.databind.JsonNode;

@DisplayName("Authentication & Security Full Integration Tests (MySQL Testcontainers)")
class AuthIntegrationTest extends BaseIntegrationTest {

    @Autowired
    @Qualifier("authStringRedisTemplate")
    private StringRedisTemplate authRedisTemplate;

    @Autowired
    private StringRedisTemplate cacheRedisTemplate;

    @Test
    @DisplayName("Sign-up flow: should persist user in real MySQL and return 200 OK")
    void signUp_ValidRequest_PersistsUserInMySQLAndReturnsSuccess() {
        SignUpRequest request = SignUpRequest.builder()
                .name("Alice Wonder")
                .userName("alice_integration")
                .email("alice_integration@example.com")
                .password("SecurePass123!")
                .build();

        ResponseEntity<JsonNode> response = restTemplate.postForEntity(
                "/api/auth/signup",
                request,
                JsonNode.class
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().get("operationType").asText()).isEqualTo("SUCCESS");
        assertThat(response.getBody().get("data").get("userName").asText()).isEqualTo("alice_integration");

        // Verify entity persisted in real MySQL container
        Optional<User> persisted = userRepository.findByUserName("alice_integration");
        assertThat(persisted).isPresent();
        assertThat(persisted.get().getEmail()).isEqualTo("alice_integration@example.com");
        assertThat(persisted.get().getCart()).isNotNull();
    }

    @Test
    @DisplayName("Sign-up duplicate: should reject duplicate username with 409 Conflict")
    void signUp_DuplicateUsername_ReturnsConflict() {
        SignUpRequest firstUser = SignUpRequest.builder()
                .name("Bob First")
                .userName("bob_duplicate")
                .email("bob_first@example.com")
                .password("Password123!")
                .build();
        restTemplate.postForEntity("/api/auth/signup", firstUser, JsonNode.class);

        SignUpRequest duplicateUser = SignUpRequest.builder()
                .name("Bob Second")
                .userName("bob_duplicate")
                .email("bob_second@example.com")
                .password("Password123!")
                .build();

        ResponseEntity<JsonNode> response = restTemplate.postForEntity(
                "/api/auth/signup",
                duplicateUser,
                JsonNode.class
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().get("operationType").asText()).isEqualTo("FAILURE");
        assertThat(response.getBody().get("code").asText()).isEqualTo("ALREADY_EXIST");
    }

    @Test
    @DisplayName("Sign-in flow: valid credentials return JWT token")
    void signIn_ValidCredentials_ReturnsJwtToken() {
        SignUpRequest user = SignUpRequest.builder()
                .name("Charlie Test")
                .userName("charlie_signin")
                .email("charlie_signin@example.com")
                .password("SecretPass456!")
                .build();
        restTemplate.postForEntity("/api/auth/signup", user, JsonNode.class);

        SignInRequest signInRequest = SignInRequest.builder()
                .userName("charlie_signin")
                .password("SecretPass456!")
                .build();

        ResponseEntity<JsonNode> response = restTemplate.postForEntity(
                "/api/auth/signin",
                signInRequest,
                JsonNode.class
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().get("operationType").asText()).isEqualTo("SUCCESS");

        String token = response.getBody().get("data").get("token").asText();
        assertThat(token).isNotBlank();
    }

    @Test
    @DisplayName("Protected profile flow: GET /api/users/me with Bearer JWT returns current user profile")
    void getCurrentUserProfile_WithValidBearerToken_ReturnsProfile() {
        SignUpRequest user = SignUpRequest.builder()
                .name("Diana Prince")
                .userName("diana_profile")
                .email("diana_profile@example.com")
                .password("AmazonPass789!")
                .build();
        restTemplate.postForEntity("/api/auth/signup", user, JsonNode.class);

        SignInRequest signInRequest = SignInRequest.builder()
                .userName("diana_profile")
                .password("AmazonPass789!")
                .build();

        ResponseEntity<JsonNode> signInResponse = restTemplate.postForEntity(
                "/api/auth/signin",
                signInRequest,
                JsonNode.class
        );
        String jwtToken = signInResponse.getBody().get("data").get("token").asText();

        HttpHeaders headers = createAuthHeaders(jwtToken);
        HttpEntity<Void> requestEntity = new HttpEntity<>(headers);

        ResponseEntity<JsonNode> profileResponse = restTemplate.exchange(
                "/api/users/me",
                HttpMethod.GET,
                requestEntity,
                JsonNode.class
        );

        assertThat(profileResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(profileResponse.getBody()).isNotNull();
        assertThat(profileResponse.getBody().get("data").get("userName").asText()).isEqualTo("diana_profile");
        assertThat(profileResponse.getBody().get("data").get("email").asText()).isEqualTo("diana_profile@example.com");
    }

    @Test
    @DisplayName("Sign-in failure: wrong password returns 401 Unauthorized")
    void signIn_WrongPassword_ReturnsUnauthorized() {
        SignUpRequest user = SignUpRequest.builder()
                .name("Edward Kenway")
                .userName("edward_pass")
                .email("edward_pass@example.com")
                .password("RealPassword123!")
                .build();
        restTemplate.postForEntity("/api/auth/signup", user, JsonNode.class);

        SignInRequest wrongRequest = SignInRequest.builder()
                .userName("edward_pass")
                .password("WrongPassword999!")
                .build();

        ResponseEntity<JsonNode> response = restTemplate.postForEntity(
                "/api/auth/signin",
                wrongRequest,
                JsonNode.class
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().get("operationType").asText()).isEqualTo("FAILURE");
    }

    @Test
    @DisplayName("Protected endpoint: access without token returns 401 Unauthorized")
    void getCurrentUserProfile_WithoutToken_ReturnsUnauthorized() {
        ResponseEntity<JsonNode> response = restTemplate.getForEntity(
                "/api/users/me",
                JsonNode.class
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("Logout with refresh token: revokes session family idempotently without requiring access token")
    void logout_ValidRefreshToken_RevokesSessionIdempotentlyWithoutAccessToken() {
        SignUpRequest user = SignUpRequest.builder()
                .name("Frank Castle")
                .userName("frank_logout")
                .email("frank_logout@example.com")
                .password("Punisher123!")
                .build();
        restTemplate.postForEntity("/api/auth/signup", user, JsonNode.class);

        SignInRequest signInRequest = SignInRequest.builder()
                .userName("frank_logout")
                .password("Punisher123!")
                .build();
        JsonNode deviceAData = restTemplate.postForEntity("/api/auth/signin", signInRequest, JsonNode.class)
                .getBody().get("data");
        JsonNode deviceBData = restTemplate.postForEntity("/api/auth/signin", signInRequest, JsonNode.class)
                .getBody().get("data");

        String accessTokenA = deviceAData.get("token").asText();
        String refreshTokenA = deviceAData.get("refreshToken").asText();
        String accessTokenB = deviceBData.get("token").asText();
        HttpEntity<Void> authEntityA = new HttpEntity<>(createAuthHeaders(accessTokenA));

        ResponseEntity<JsonNode> profileBeforeLogout = restTemplate.exchange(
                "/api/users/me", HttpMethod.GET, authEntityA, JsonNode.class);
        assertThat(profileBeforeLogout.getStatusCode()).isEqualTo(HttpStatus.OK);

        // Logout with ONLY refreshToken in body (no Authorization header)
        ResponseEntity<JsonNode> logoutResponse = restTemplate.postForEntity(
                "/api/auth/logout",
                new LogoutRequest(refreshTokenA),
                JsonNode.class
        );
        assertThat(logoutResponse.getStatusCode()).isEqualTo(HttpStatus.OK);

        // Idempotent second call still returns 200 OK
        ResponseEntity<JsonNode> secondLogoutResponse = restTemplate.postForEntity(
                "/api/auth/logout",
                new LogoutRequest(refreshTokenA),
                JsonNode.class
        );
        assertThat(secondLogoutResponse.getStatusCode()).isEqualTo(HttpStatus.OK);

        // Device A's access token & refresh token are both revoked
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET, authEntityA, JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(restTemplate.postForEntity("/api/auth/refresh",
                new RefreshTokenRequest(refreshTokenA), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        // Device B remains active
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(accessTokenB)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("Refresh token rotation: issues new token pair and rejects reused old refresh token")
    void refreshToken_ValidToken_RotatesAndRejectsReusedOldToken() {
        SignUpRequest user = SignUpRequest.builder()
                .name("Grace Hopper")
                .userName("grace_refresh")
                .email("grace_refresh@example.com")
                .password("Compiler123!")
                .build();
        restTemplate.postForEntity("/api/auth/signup", user, JsonNode.class);

        SignInRequest signInRequest = SignInRequest.builder()
                .userName("grace_refresh")
                .password("Compiler123!")
                .build();
        ResponseEntity<JsonNode> signInResponse = restTemplate.postForEntity("/api/auth/signin", signInRequest, JsonNode.class);
        String oldRefreshToken = signInResponse.getBody().get("data").get("refreshToken").asText();
        assertThat(oldRefreshToken).isNotBlank();

        ResponseEntity<JsonNode> refreshResponse = restTemplate.postForEntity(
                "/api/auth/refresh",
                new RefreshTokenRequest(oldRefreshToken),
                JsonNode.class
        );
        assertThat(refreshResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        String newAccessToken = refreshResponse.getBody().get("data").get("token").asText();
        String newRefreshToken = refreshResponse.getBody().get("data").get("refreshToken").asText();
        assertThat(newAccessToken).isNotBlank();
        assertThat(newRefreshToken).isNotBlank().isNotEqualTo(oldRefreshToken);

        ResponseEntity<JsonNode> profileWithNewAccess = restTemplate.exchange(
                "/api/users/me",
                HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(newAccessToken)),
                JsonNode.class
        );
        assertThat(profileWithNewAccess.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<JsonNode> reusedRefreshResponse = restTemplate.postForEntity(
                "/api/auth/refresh",
                new RefreshTokenRequest(oldRefreshToken),
                JsonNode.class
        );
        assertThat(reusedRefreshResponse.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("Password change revokes all active access and refresh tokens across all sessions")
    void changePassword_RevokesAllSessionsAcrossDevices() {
        SignUpRequest user = SignUpRequest.builder()
                .name("Alan Turing")
                .userName("alan_pw_revoke")
                .email("alan_pw_revoke@example.com")
                .password("Enigma123!")
                .build();
        restTemplate.postForEntity("/api/auth/signup", user, JsonNode.class);

        SignInRequest signInRequest = SignInRequest.builder()
                .userName("alan_pw_revoke")
                .password("Enigma123!")
                .build();
        JsonNode deviceAData = restTemplate.postForEntity("/api/auth/signin", signInRequest, JsonNode.class).getBody().get("data");
        JsonNode deviceBData = restTemplate.postForEntity("/api/auth/signin", signInRequest, JsonNode.class).getBody().get("data");

        String tokenA = deviceAData.get("token").asText();
        String refreshA = deviceAData.get("refreshToken").asText();
        String tokenB = deviceBData.get("token").asText();
        String refreshB = deviceBData.get("refreshToken").asText();

        ChangePasswordRequest changePasswordRequest = ChangePasswordRequest.builder()
                .currentPassword("Enigma123!")
                .newPassword("Bombe456!")
                .confirmPassword("Bombe456!")
                .build();
        ResponseEntity<JsonNode> changePwResponse = restTemplate.exchange(
                "/api/users/change-password",
                HttpMethod.PUT,
                new HttpEntity<>(changePasswordRequest, createAuthHeaders(tokenA)),
                JsonNode.class
        );
        assertThat(changePwResponse.getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(tokenA)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(tokenB)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(restTemplate.postForEntity("/api/auth/refresh",
                new RefreshTokenRequest(refreshA), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(restTemplate.postForEntity("/api/auth/refresh",
                new RefreshTokenRequest(refreshB), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        SignInRequest newSignInRequest = SignInRequest.builder()
                .userName("alan_pw_revoke")
                .password("Bombe456!")
                .build();
        ResponseEntity<JsonNode> reLoginResponse = restTemplate.postForEntity("/api/auth/signin", newSignInRequest, JsonNode.class);
        assertThat(reLoginResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        String freshToken = reLoginResponse.getBody().get("data").get("token").asText();

        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(freshToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("Reuse detection: replaying rotated refresh token revokes entire family without affecting other device sessions")
    void refreshToken_ReuseAttack_RevokesEntireFamilyWithoutAffectingOtherSession() {
        SignUpRequest user = SignUpRequest.builder()
                .name("Ada Lovelace")
                .userName("ada_reuse")
                .email("ada_reuse@example.com")
                .password("Analytical123!")
                .build();
        restTemplate.postForEntity("/api/auth/signup", user, JsonNode.class);

        SignInRequest signInRequest = SignInRequest.builder()
                .userName("ada_reuse")
                .password("Analytical123!")
                .build();
        JsonNode deviceAData = restTemplate.postForEntity("/api/auth/signin", signInRequest, JsonNode.class).getBody().get("data");
        JsonNode deviceBData = restTemplate.postForEntity("/api/auth/signin", signInRequest, JsonNode.class).getBody().get("data");

        String rt1A = deviceAData.get("refreshToken").asText();
        String atB = deviceBData.get("token").asText();
        String rtB = deviceBData.get("refreshToken").asText();

        // Device A rotates RT1_A -> (AT2_A, RT2_A)
        JsonNode rotatedData = restTemplate.postForEntity("/api/auth/refresh",
                new RefreshTokenRequest(rt1A), JsonNode.class).getBody().get("data");
        String at2A = rotatedData.get("token").asText();
        String rt2A = rotatedData.get("refreshToken").asText();

        // Replay attack using old RT1_A -> triggers family revocation
        ResponseEntity<JsonNode> reuseAttempt = restTemplate.postForEntity("/api/auth/refresh",
                new RefreshTokenRequest(rt1A), JsonNode.class);
        assertThat(reuseAttempt.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // Device A's newest RT2_A and AT2_A are both invalidated immediately
        assertThat(restTemplate.postForEntity("/api/auth/refresh",
                new RefreshTokenRequest(rt2A), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(at2A)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        // Device B's independent family remains completely unaffected
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(atB)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(restTemplate.postForEntity("/api/auth/refresh",
                new RefreshTokenRequest(rtB), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("Soft-delete revocation: admin soft-deleting user immediately invalidates active access and refresh tokens")
    void deleteUser_SoftDeletedUser_RejectsActiveAccessAndRefreshTokens() {
        SignUpRequest user = SignUpRequest.builder()
                .name("Soft Delete Target")
                .userName("target_soft_del")
                .email("target_soft_del@example.com")
                .password("TargetPass123!")
                .build();
        Integer userId = restTemplate.postForEntity("/api/auth/signup", user, JsonNode.class)
                .getBody().get("data").get("id").asInt();

        SignInRequest signInRequest = SignInRequest.builder()
                .userName("target_soft_del")
                .password("TargetPass123!")
                .build();
        JsonNode signInData = restTemplate.postForEntity("/api/auth/signin", signInRequest, JsonNode.class)
                .getBody().get("data");
        String accessToken = signInData.get("token").asText();
        String refreshToken = signInData.get("refreshToken").asText();

        String adminToken = createAdminAndGetToken("admin_soft_del");
        ResponseEntity<JsonNode> deleteRes = restTemplate.exchange(
                "/api/users/" + userId,
                HttpMethod.DELETE,
                new HttpEntity<>(createAuthHeaders(adminToken)),
                JsonNode.class
        );
        assertThat(deleteRes.getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(accessToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(restTemplate.postForEntity("/api/auth/refresh",
                new RefreshTokenRequest(refreshToken), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("Logout-all: authenticated user revokes all active access and refresh tokens across all devices")
    void logoutAll_AuthenticatedUser_RevokesAllDeviceSessions() {
        SignUpRequest user = SignUpRequest.builder()
                .name("Linus Torvalds")
                .userName("linus_logout_all")
                .email("linus_logout_all@example.com")
                .password("KernelPass123!")
                .build();
        restTemplate.postForEntity("/api/auth/signup", user, JsonNode.class);

        SignInRequest signInRequest = SignInRequest.builder()
                .userName("linus_logout_all")
                .password("KernelPass123!")
                .build();
        JsonNode deviceAData = restTemplate.postForEntity("/api/auth/signin", signInRequest, JsonNode.class)
                .getBody().get("data");
        JsonNode deviceBData = restTemplate.postForEntity("/api/auth/signin", signInRequest, JsonNode.class)
                .getBody().get("data");

        String atA = deviceAData.get("token").asText();
        String rtA = deviceAData.get("refreshToken").asText();
        String atB = deviceBData.get("token").asText();
        String rtB = deviceBData.get("refreshToken").asText();

        ResponseEntity<JsonNode> unauthLogoutAll = restTemplate.postForEntity("/api/auth/logout-all", null, JsonNode.class);
        assertThat(unauthLogoutAll.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        ResponseEntity<JsonNode> logoutAllRes = restTemplate.exchange(
                "/api/auth/logout-all",
                HttpMethod.POST,
                new HttpEntity<>(createAuthHeaders(atA)),
                JsonNode.class
        );
        assertThat(logoutAllRes.getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(atA)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(atB)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(restTemplate.postForEntity("/api/auth/refresh",
                new RefreshTokenRequest(rtA), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(restTemplate.postForEntity("/api/auth/refresh",
                new RefreshTokenRequest(rtB), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(authRedisTemplate.hasKey("auth:revoked-before:linus_logout_all")).isTrue();
        assertThat(cacheRedisTemplate.hasKey("auth:revoked-before:linus_logout_all")).isFalse();
    }

    @Test
    @DisplayName("Concurrency Refresh vs Refresh: only one concurrent refresh succeeds and reuse revokes family")
    void refreshToken_ConcurrentRequests_OnlyOneSucceedsAndReuseRevokesFamily() throws Exception {
        SignUpRequest user = SignUpRequest.builder()
                .name("Ada Concurrent")
                .userName("ada_concurrent_refresh")
                .email("ada_concurrent_refresh@example.com")
                .password("Concurrency123!")
                .build();
        restTemplate.postForEntity("/api/auth/signup", user, JsonNode.class);

        SignInRequest signInRequest = SignInRequest.builder()
                .userName("ada_concurrent_refresh")
                .password("Concurrency123!")
                .build();
        String refreshToken = restTemplate.postForEntity("/api/auth/signin", signInRequest, JsonNode.class)
                .getBody().get("data").get("refreshToken").asText();

        int threadCount = 5;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();

        for (int i = 0; i < threadCount; i++) {
            futures.add(executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await(5, TimeUnit.SECONDS);
                return restTemplate.postForEntity("/api/auth/refresh",
                        new RefreshTokenRequest(refreshToken), JsonNode.class);
            }));
        }

        assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
        startLatch.countDown();

        List<ResponseEntity<JsonNode>> responses = new ArrayList<>();
        for (Future<ResponseEntity<JsonNode>> future : futures) {
            responses.add(future.get(15, TimeUnit.SECONDS));
        }
        executor.shutdown();

        long okCount = responses.stream().filter(r -> r.getStatusCode() == HttpStatus.OK).count();
        long badRequestCount = responses.stream().filter(r -> r.getStatusCode() == HttpStatus.BAD_REQUEST).count();
        assertThat(okCount).isEqualTo(1);
        assertThat(badRequestCount).isEqualTo(threadCount - 1);

        ResponseEntity<JsonNode> winner = responses.stream()
                .filter(r -> r.getStatusCode() == HttpStatus.OK)
                .findFirst()
                .orElseThrow();
        String winnerNewRefresh = winner.getBody().get("data").get("refreshToken").asText();
        String winnerNewAccess = winner.getBody().get("data").get("token").asText();

        // Losing concurrent attempts triggered reuse detection, revoking the entire family including winner's tokens
        assertThat(restTemplate.postForEntity("/api/auth/refresh",
                new RefreshTokenRequest(winnerNewRefresh), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(winnerNewAccess)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("Concurrency Logout vs Logout: all concurrent requests return 200 OK and revoke session")
    void logout_ConcurrentRequests_AllReturnOkAndSessionRevoked() throws Exception {
        SignUpRequest user = SignUpRequest.builder()
                .name("Alan Concurrent")
                .userName("alan_concurrent_logout")
                .email("alan_concurrent_logout@example.com")
                .password("Concurrency123!")
                .build();
        restTemplate.postForEntity("/api/auth/signup", user, JsonNode.class);

        SignInRequest signInRequest = SignInRequest.builder()
                .userName("alan_concurrent_logout")
                .password("Concurrency123!")
                .build();
        JsonNode data = restTemplate.postForEntity("/api/auth/signin", signInRequest, JsonNode.class)
                .getBody().get("data");
        String accessToken = data.get("token").asText();
        String refreshToken = data.get("refreshToken").asText();

        int threadCount = 5;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();

        for (int i = 0; i < threadCount; i++) {
            futures.add(executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await(5, TimeUnit.SECONDS);
                return restTemplate.postForEntity("/api/auth/logout",
                        new LogoutRequest(refreshToken), JsonNode.class);
            }));
        }

        assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
        startLatch.countDown();

        for (Future<ResponseEntity<JsonNode>> future : futures) {
            ResponseEntity<JsonNode> res = future.get(15, TimeUnit.SECONDS);
            assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        executor.shutdown();

        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(accessToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(restTemplate.postForEntity("/api/auth/refresh",
                new RefreshTokenRequest(refreshToken), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("Concurrency Refresh vs Logout: session family and any newly rotated tokens are always revoked")
    void refreshAndLogout_ConcurrentRequests_SessionAlwaysRevoked() throws Exception {
        SignUpRequest user = SignUpRequest.builder()
                .name("Grace Concurrent")
                .userName("grace_refresh_logout")
                .email("grace_refresh_logout@example.com")
                .password("Concurrency123!")
                .build();
        restTemplate.postForEntity("/api/auth/signup", user, JsonNode.class);

        SignInRequest signInRequest = SignInRequest.builder()
                .userName("grace_refresh_logout")
                .password("Concurrency123!")
                .build();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 5; round++) {
                JsonNode signInData = restTemplate.postForEntity("/api/auth/signin", signInRequest, JsonNode.class)
                        .getBody().get("data");
                String rt1 = signInData.get("refreshToken").asText();
                String at1 = signInData.get("token").asText();

                CountDownLatch readyLatch = new CountDownLatch(2);
                CountDownLatch startLatch = new CountDownLatch(1);

                Future<ResponseEntity<JsonNode>> refreshFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.postForEntity("/api/auth/refresh",
                            new RefreshTokenRequest(rt1), JsonNode.class);
                });

                Future<ResponseEntity<JsonNode>> logoutFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.postForEntity("/api/auth/logout",
                            new LogoutRequest(rt1), JsonNode.class);
                });

                assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
                startLatch.countDown();

                ResponseEntity<JsonNode> refreshRes = refreshFuture.get(15, TimeUnit.SECONDS);
                ResponseEntity<JsonNode> logoutRes = logoutFuture.get(15, TimeUnit.SECONDS);

                assertThat(logoutRes.getStatusCode()).isEqualTo(HttpStatus.OK);

                // Original tokens must be invalid after concurrent refresh + logout
                assertThat(restTemplate.postForEntity("/api/auth/refresh",
                        new RefreshTokenRequest(rt1), JsonNode.class).getStatusCode())
                        .isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                        new HttpEntity<>(createAuthHeaders(at1)), JsonNode.class).getStatusCode())
                        .isEqualTo(HttpStatus.UNAUTHORIZED);

                // Even if refresh won the lock first, logout must have subsequently revoked RT2 & AT2
                if (refreshRes.getStatusCode() == HttpStatus.OK) {
                    String rt2 = refreshRes.getBody().get("data").get("refreshToken").asText();
                    String at2 = refreshRes.getBody().get("data").get("token").asText();
                    assertThat(restTemplate.postForEntity("/api/auth/refresh",
                            new RefreshTokenRequest(rt2), JsonNode.class).getStatusCode())
                            .isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                            new HttpEntity<>(createAuthHeaders(at2)), JsonNode.class).getStatusCode())
                            .isEqualTo(HttpStatus.UNAUTHORIZED);
                } else {
                    assertThat(refreshRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                }
            }
        } finally {
            executor.shutdown();
        }
    }
}
