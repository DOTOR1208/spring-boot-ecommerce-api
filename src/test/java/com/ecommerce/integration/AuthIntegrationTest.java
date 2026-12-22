package com.ecommerce.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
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
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;

import com.ecommerce.dto.request.ChangePasswordRequest;
import com.ecommerce.dto.request.ChangeUserRolesRequest;
import com.ecommerce.dto.request.LogoutRequest;
import com.ecommerce.dto.request.RefreshTokenRequest;
import com.ecommerce.dto.request.SignInRequest;
import com.ecommerce.dto.request.SignUpRequest;
import com.ecommerce.dto.request.UserRequestDto;
import com.ecommerce.model.User;
import com.ecommerce.service.RefreshTokenService;
import com.fasterxml.jackson.databind.JsonNode;

@DisplayName("Authentication & Security Full Integration Tests (MySQL Testcontainers)")
class AuthIntegrationTest extends BaseIntegrationTest {

    @Autowired
    @Qualifier("authStringRedisTemplate")
    private StringRedisTemplate authRedisTemplate;

    @Autowired
    private StringRedisTemplate cacheRedisTemplate;

    @Autowired
    private RefreshTokenService refreshTokenService;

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

        Integer linusId = userRepository.findByUserName("linus_logout_all").orElseThrow().getId();
        assertThat(authRedisTemplate.hasKey("auth:min-token-version:" + linusId)).isTrue();
        assertThat(cacheRedisTemplate.hasKey("auth:min-token-version:" + linusId)).isFalse();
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

    @Test
    @DisplayName("C1 - Concurrency Refresh vs Delete User: no active session survives soft-delete")
    void refreshAndDeleteUser_ConcurrentRequests_NoActiveSessionSurvives() throws Exception {
        String adminToken = createAdminAndGetToken("admin_c1_delete_race");
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 3; round++) {
                String username = "c1_target_" + round;
                SignUpRequest signUp = SignUpRequest.builder()
                        .name("C1 Target " + round)
                        .userName(username)
                        .email(username + "@example.com")
                        .password("Concurrency123!")
                        .build();
                JsonNode createdUser = restTemplate.postForEntity("/api/auth/signup", signUp, JsonNode.class)
                        .getBody().get("data");
                Integer userId = createdUser.get("id").asInt();

                JsonNode signInData = restTemplate.postForEntity("/api/auth/signin",
                        SignInRequest.builder().userName(username).password("Concurrency123!").build(),
                        JsonNode.class).getBody().get("data");
                String rt1 = signInData.get("refreshToken").asText();

                CountDownLatch readyLatch = new CountDownLatch(2);
                CountDownLatch startLatch = new CountDownLatch(1);

                Future<ResponseEntity<JsonNode>> refreshFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.postForEntity("/api/auth/refresh",
                            new RefreshTokenRequest(rt1), JsonNode.class);
                });

                Future<ResponseEntity<JsonNode>> deleteFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.exchange("/api/users/" + userId, HttpMethod.DELETE,
                            new HttpEntity<>(createAuthHeaders(adminToken)), JsonNode.class);
                });

                assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
                startLatch.countDown();

                ResponseEntity<JsonNode> refreshRes = refreshFuture.get(15, TimeUnit.SECONDS);
                ResponseEntity<JsonNode> deleteRes = deleteFuture.get(15, TimeUnit.SECONDS);

                assertThat(deleteRes.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(restTemplate.postForEntity("/api/auth/refresh",
                        new RefreshTokenRequest(rt1), JsonNode.class).getStatusCode())
                        .isEqualTo(HttpStatus.BAD_REQUEST);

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

    @Test
    @DisplayName("C2 - Concurrency Sign In vs Delete User: cannot create or retain session for deleted user")
    void signInAndDeleteUser_ConcurrentAndInterleaved_RejectsDeletedUserSession() throws Exception {
        String adminToken = createAdminAndGetToken("admin_c2_signin_delete");

        // 1. Deterministic interleaving: user deleted right after credential check, before session creation
        SignUpRequest signUp = SignUpRequest.builder()
                .name("C2 Interleaved")
                .userName("c2_interleaved")
                .email("c2_interleaved@example.com")
                .password("Concurrency123!")
                .build();
        Integer interleavedId = restTemplate.postForEntity("/api/auth/signup", signUp, JsonNode.class)
                .getBody().get("data").get("id").asInt();
        String capturedHash = userRepository.findByUserName("c2_interleaved").orElseThrow().getPassword();

        ResponseEntity<JsonNode> delRes = restTemplate.exchange("/api/users/" + interleavedId, HttpMethod.DELETE,
                new HttpEntity<>(createAuthHeaders(adminToken)), JsonNode.class);
        assertThat(delRes.getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThatThrownBy(() -> refreshTokenService.createInitialSession("c2_interleaved", capturedHash))
                .isInstanceOf(DisabledException.class);

        // 2. Full HTTP concurrent race
        SignUpRequest raceUser = SignUpRequest.builder()
                .name("C2 HTTP Race")
                .userName("c2_http_race")
                .email("c2_http_race@example.com")
                .password("Concurrency123!")
                .build();
        Integer raceUserId = restTemplate.postForEntity("/api/auth/signup", raceUser, JsonNode.class)
                .getBody().get("data").get("id").asInt();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch readyLatch = new CountDownLatch(2);
            CountDownLatch startLatch = new CountDownLatch(1);

            Future<ResponseEntity<JsonNode>> signInFuture = executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await(5, TimeUnit.SECONDS);
                return restTemplate.postForEntity("/api/auth/signin",
                        SignInRequest.builder().userName("c2_http_race").password("Concurrency123!").build(),
                        JsonNode.class);
            });

            Future<ResponseEntity<JsonNode>> deleteFuture = executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await(5, TimeUnit.SECONDS);
                return restTemplate.exchange("/api/users/" + raceUserId, HttpMethod.DELETE,
                        new HttpEntity<>(createAuthHeaders(adminToken)), JsonNode.class);
            });

            assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();

            ResponseEntity<JsonNode> signInRes = signInFuture.get(15, TimeUnit.SECONDS);
            ResponseEntity<JsonNode> deleteRaceRes = deleteFuture.get(15, TimeUnit.SECONDS);
            assertThat(deleteRaceRes.getStatusCode()).isEqualTo(HttpStatus.OK);

            if (signInRes.getStatusCode() == HttpStatus.OK) {
                String rt = signInRes.getBody().get("data").get("refreshToken").asText();
                String at = signInRes.getBody().get("data").get("token").asText();
                assertThat(restTemplate.postForEntity("/api/auth/refresh",
                        new RefreshTokenRequest(rt), JsonNode.class).getStatusCode())
                        .isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                        new HttpEntity<>(createAuthHeaders(at)), JsonNode.class).getStatusCode())
                        .isEqualTo(HttpStatus.UNAUTHORIZED);
            } else {
                assertThat(signInRes.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
            }
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("C3 - Concurrency Sign In vs Change Password: stale password hash cannot create session after password change")
    void signInAndChangePassword_ConcurrentAndInterleaved_RejectsOldPasswordSession() throws Exception {
        SignUpRequest signUp = SignUpRequest.builder()
                .name("C3 User")
                .userName("c3_signin_pass")
                .email("c3_signin_pass@example.com")
                .password("OldPassword123!")
                .build();
        restTemplate.postForEntity("/api/auth/signup", signUp, JsonNode.class);

        String atInitial = restTemplate.postForEntity("/api/auth/signin",
                SignInRequest.builder().userName("c3_signin_pass").password("OldPassword123!").build(),
                JsonNode.class).getBody().get("data").get("token").asText();
        String oldPasswordHash = userRepository.findByUserName("c3_signin_pass").orElseThrow().getPassword();

        // 1. Deterministic interleaving: BCrypt succeeded with oldPasswordHash, then changePassword commits
        ChangePasswordRequest changeReq = ChangePasswordRequest.builder()
                .currentPassword("OldPassword123!")
                .newPassword("NewPassword456!")
                .confirmPassword("NewPassword456!")
                .build();
        ResponseEntity<JsonNode> changeRes = restTemplate.exchange("/api/users/change-password", HttpMethod.PUT,
                new HttpEntity<>(changeReq, createAuthHeaders(atInitial)), JsonNode.class);
        assertThat(changeRes.getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThatThrownBy(() -> refreshTokenService.createInitialSession("c3_signin_pass", oldPasswordHash))
                .isInstanceOf(BadCredentialsException.class);

        // 2. Concurrent HTTP race between signIn(NewPassword456!) and changePassword(NewPassword456! -> FinalPassword789!)
        String atForSecondChange = restTemplate.postForEntity("/api/auth/signin",
                SignInRequest.builder().userName("c3_signin_pass").password("NewPassword456!").build(),
                JsonNode.class).getBody().get("data").get("token").asText();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch readyLatch = new CountDownLatch(2);
            CountDownLatch startLatch = new CountDownLatch(1);

            Future<ResponseEntity<JsonNode>> signInOldFuture = executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await(5, TimeUnit.SECONDS);
                return restTemplate.postForEntity("/api/auth/signin",
                        SignInRequest.builder().userName("c3_signin_pass").password("NewPassword456!").build(),
                        JsonNode.class);
            });

            Future<ResponseEntity<JsonNode>> changePassFuture = executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await(5, TimeUnit.SECONDS);
                ChangePasswordRequest req2 = ChangePasswordRequest.builder()
                        .currentPassword("NewPassword456!")
                        .newPassword("FinalPassword789!")
                        .confirmPassword("FinalPassword789!")
                        .build();
                return restTemplate.exchange("/api/users/change-password", HttpMethod.PUT,
                        new HttpEntity<>(req2, createAuthHeaders(atForSecondChange)), JsonNode.class);
            });

            assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();

            ResponseEntity<JsonNode> signInOldRes = signInOldFuture.get(15, TimeUnit.SECONDS);
            ResponseEntity<JsonNode> changePassRes = changePassFuture.get(15, TimeUnit.SECONDS);
            assertThat(changePassRes.getStatusCode()).isEqualTo(HttpStatus.OK);

            if (signInOldRes.getStatusCode() == HttpStatus.OK) {
                // If signIn acquired S-lock before changePassword acquired X-lock, changePassword subsequently revoked it
                String rt = signInOldRes.getBody().get("data").get("refreshToken").asText();
                assertThat(restTemplate.postForEntity("/api/auth/refresh",
                        new RefreshTokenRequest(rt), JsonNode.class).getStatusCode())
                        .isEqualTo(HttpStatus.BAD_REQUEST);
            } else {
                assertThat(signInOldRes.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
            }

            // New password signs in cleanly
            assertThat(restTemplate.postForEntity("/api/auth/signin",
                    SignInRequest.builder().userName("c3_signin_pass").password("FinalPassword789!").build(),
                    JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("C4 - Concurrency Refresh vs Change Password: no rotated refresh token survives password change")
    void refreshAndChangePassword_ConcurrentRequests_RevokesAllSessions() throws Exception {
        SignUpRequest signUp = SignUpRequest.builder()
                .name("C4 User")
                .userName("c4_refresh_pass")
                .email("c4_refresh_pass@example.com")
                .password("PassRound0!")
                .build();
        restTemplate.postForEntity("/api/auth/signup", signUp, JsonNode.class);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 3; round++) {
                String currentPass = "PassRound" + round + "!";
                String nextPass = "PassRound" + (round + 1) + "!";

                JsonNode devA = restTemplate.postForEntity("/api/auth/signin",
                        SignInRequest.builder().userName("c4_refresh_pass").password(currentPass).build(),
                        JsonNode.class).getBody().get("data");
                JsonNode devB = restTemplate.postForEntity("/api/auth/signin",
                        SignInRequest.builder().userName("c4_refresh_pass").password(currentPass).build(),
                        JsonNode.class).getBody().get("data");

                String atA = devA.get("token").asText();
                String rtB = devB.get("refreshToken").asText();

                CountDownLatch readyLatch = new CountDownLatch(2);
                CountDownLatch startLatch = new CountDownLatch(1);

                Future<ResponseEntity<JsonNode>> refreshFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.postForEntity("/api/auth/refresh",
                            new RefreshTokenRequest(rtB), JsonNode.class);
                });

                Future<ResponseEntity<JsonNode>> changeFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    ChangePasswordRequest req = ChangePasswordRequest.builder()
                            .currentPassword(currentPass)
                            .newPassword(nextPass)
                            .confirmPassword(nextPass)
                            .build();
                    return restTemplate.exchange("/api/users/change-password", HttpMethod.PUT,
                            new HttpEntity<>(req, createAuthHeaders(atA)), JsonNode.class);
                });

                assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
                startLatch.countDown();

                ResponseEntity<JsonNode> refreshRes = refreshFuture.get(15, TimeUnit.SECONDS);
                ResponseEntity<JsonNode> changeRes = changeFuture.get(15, TimeUnit.SECONDS);

                assertThat(changeRes.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(restTemplate.postForEntity("/api/auth/refresh",
                        new RefreshTokenRequest(rtB), JsonNode.class).getStatusCode())
                        .isEqualTo(HttpStatus.BAD_REQUEST);

                if (refreshRes.getStatusCode() == HttpStatus.OK) {
                    String rtB2 = refreshRes.getBody().get("data").get("refreshToken").asText();
                    assertThat(restTemplate.postForEntity("/api/auth/refresh",
                            new RefreshTokenRequest(rtB2), JsonNode.class).getStatusCode())
                            .isEqualTo(HttpStatus.BAD_REQUEST);
                } else {
                    assertThat(refreshRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                }
            }
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("C5 & Logout All vs Refresh - Concurrency across multiple families: zero deadlock and all sessions revoked")
    void logoutAndLogoutAllAndRefresh_ConcurrentRequests_NoDeadlockAndAllSessionsRevoked() throws Exception {
        SignUpRequest signUp = SignUpRequest.builder()
                .name("C5 Multi Device")
                .userName("c5_multidevice")
                .email("c5_multidevice@example.com")
                .password("Concurrency123!")
                .build();
        restTemplate.postForEntity("/api/auth/signup", signUp, JsonNode.class);

        SignInRequest signIn = SignInRequest.builder()
                .userName("c5_multidevice")
                .password("Concurrency123!")
                .build();

        ExecutorService executor = Executors.newFixedThreadPool(3);
        try {
            for (int round = 0; round < 5; round++) {
                JsonNode devA = restTemplate.postForEntity("/api/auth/signin", signIn, JsonNode.class).getBody().get("data");
                JsonNode devB = restTemplate.postForEntity("/api/auth/signin", signIn, JsonNode.class).getBody().get("data");
                JsonNode devC = restTemplate.postForEntity("/api/auth/signin", signIn, JsonNode.class).getBody().get("data");

                String rtA = devA.get("refreshToken").asText();
                String atB = devB.get("token").asText();
                String rtB = devB.get("refreshToken").asText();
                String rtC = devC.get("refreshToken").asText();

                CountDownLatch readyLatch = new CountDownLatch(3);
                CountDownLatch startLatch = new CountDownLatch(1);

                Future<ResponseEntity<JsonNode>> logoutAFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.postForEntity("/api/auth/logout",
                            new LogoutRequest(rtA), JsonNode.class);
                });

                Future<ResponseEntity<JsonNode>> logoutAllFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.exchange("/api/auth/logout-all", HttpMethod.POST,
                            new HttpEntity<>(createAuthHeaders(atB)), JsonNode.class);
                });

                Future<ResponseEntity<JsonNode>> refreshCFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.postForEntity("/api/auth/refresh",
                            new RefreshTokenRequest(rtC), JsonNode.class);
                });

                assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
                startLatch.countDown();

                ResponseEntity<JsonNode> logoutARes = logoutAFuture.get(15, TimeUnit.SECONDS);
                ResponseEntity<JsonNode> logoutAllRes = logoutAllFuture.get(15, TimeUnit.SECONDS);
                ResponseEntity<JsonNode> refreshCRes = refreshCFuture.get(15, TimeUnit.SECONDS);

                assertThat(logoutARes.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(logoutAllRes.getStatusCode()).isEqualTo(HttpStatus.OK);

                assertThat(restTemplate.postForEntity("/api/auth/refresh",
                        new RefreshTokenRequest(rtA), JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(restTemplate.postForEntity("/api/auth/refresh",
                        new RefreshTokenRequest(rtB), JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(restTemplate.postForEntity("/api/auth/refresh",
                        new RefreshTokenRequest(rtC), JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

                if (refreshCRes.getStatusCode() == HttpStatus.OK) {
                    String rtC2 = refreshCRes.getBody().get("data").get("refreshToken").asText();
                    assertThat(restTemplate.postForEntity("/api/auth/refresh",
                            new RefreshTokenRequest(rtC2), JsonNode.class).getStatusCode())
                            .isEqualTo(HttpStatus.BAD_REQUEST);
                } else {
                    assertThat(refreshCRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                }
            }
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("C7 - Concurrent Logout All: multiple simultaneous logout-all requests complete consistently without deadlock")
    void logoutAll_ConcurrentRequests_ConsistentRevocationWithoutDeadlock() throws Exception {
        SignUpRequest signUp = SignUpRequest.builder()
                .name("C7 User")
                .userName("c7_concurrent_logout_all")
                .email("c7_concurrent_logout_all@example.com")
                .password("Concurrency123!")
                .build();
        restTemplate.postForEntity("/api/auth/signup", signUp, JsonNode.class);

        SignInRequest signIn = SignInRequest.builder()
                .userName("c7_concurrent_logout_all")
                .password("Concurrency123!")
                .build();
        JsonNode devA = restTemplate.postForEntity("/api/auth/signin", signIn, JsonNode.class).getBody().get("data");
        JsonNode devB = restTemplate.postForEntity("/api/auth/signin", signIn, JsonNode.class).getBody().get("data");
        JsonNode devC = restTemplate.postForEntity("/api/auth/signin", signIn, JsonNode.class).getBody().get("data");

        List<String> accessTokens = List.of(
                devA.get("token").asText(),
                devB.get("token").asText(),
                devC.get("token").asText()
        );
        List<String> refreshTokens = List.of(
                devA.get("refreshToken").asText(),
                devB.get("refreshToken").asText(),
                devC.get("refreshToken").asText()
        );

        int threadCount = 5;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        try {
            CountDownLatch readyLatch = new CountDownLatch(threadCount);
            CountDownLatch startLatch = new CountDownLatch(1);
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();

            for (int i = 0; i < threadCount; i++) {
                final String tokenToUse = accessTokens.get(i % accessTokens.size());
                futures.add(executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.exchange("/api/auth/logout-all", HttpMethod.POST,
                            new HttpEntity<>(createAuthHeaders(tokenToUse)), JsonNode.class);
                }));
            }

            assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();

            long okCount = 0;
            for (Future<ResponseEntity<JsonNode>> future : futures) {
                ResponseEntity<JsonNode> res = future.get(15, TimeUnit.SECONDS);
                assertThat(res.getStatusCode()).isIn(HttpStatus.OK, HttpStatus.UNAUTHORIZED);
                if (res.getStatusCode() == HttpStatus.OK) {
                    okCount++;
                }
            }
            assertThat(okCount).isGreaterThanOrEqualTo(1L);

            for (String rt : refreshTokens) {
                assertThat(restTemplate.postForEntity("/api/auth/refresh",
                        new RefreshTokenRequest(rt), JsonNode.class).getStatusCode())
                        .isEqualTo(HttpStatus.BAD_REQUEST);
            }
            for (String at : accessTokens) {
                assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                        new HttpEntity<>(createAuthHeaders(at)), JsonNode.class).getStatusCode())
                        .isEqualTo(HttpStatus.UNAUTHORIZED);
            }
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("Concurrency SignUp duplicate username on MySQL: exactly one 200 OK and remaining 409 Conflict")
    void signUp_ConcurrentDuplicateUsername_OneSucceedsAndOthersReturnConflict() throws Exception {
        int threadCount = 5;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        try {
            CountDownLatch readyLatch = new CountDownLatch(threadCount);
            CountDownLatch startLatch = new CountDownLatch(1);
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();

            for (int i = 0; i < threadCount; i++) {
                final int idx = i;
                futures.add(executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    SignUpRequest req = SignUpRequest.builder()
                            .name("Dup Race " + idx)
                            .userName("mysql_dup_race_user")
                            .email("mysql_dup_race_" + idx + "@example.com")
                            .password("Concurrency123!")
                            .build();
                    return restTemplate.postForEntity("/api/auth/signup", req, JsonNode.class);
                }));
            }

            assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();

            long okCount = 0;
            long conflictCount = 0;
            for (Future<ResponseEntity<JsonNode>> future : futures) {
                ResponseEntity<JsonNode> res = future.get(15, TimeUnit.SECONDS);
                if (res.getStatusCode() == HttpStatus.OK) {
                    okCount++;
                } else if (res.getStatusCode() == HttpStatus.CONFLICT) {
                    conflictCount++;
                }
            }
            assertThat(okCount).isEqualTo(1L);
            assertThat(conflictCount).isEqualTo(threadCount - 1);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("C9 - Concurrency Whoami vs Delete User: overlap permitted during delete, subsequent whoami always 401")
    void whoamiAndDeleteUser_ConcurrentRequests_SubsequentWhoamiRejected() throws Exception {
        String adminToken = createAdminAndGetToken("admin_c9_whoami_delete");
        SignUpRequest signUp = SignUpRequest.builder()
                .name("C9 User")
                .userName("c9_whoami_user")
                .email("c9_whoami_user@example.com")
                .password("Concurrency123!")
                .build();
        Integer userId = restTemplate.postForEntity("/api/auth/signup", signUp, JsonNode.class)
                .getBody().get("data").get("id").asInt();
        String accessToken = restTemplate.postForEntity("/api/auth/signin",
                SignInRequest.builder().userName("c9_whoami_user").password("Concurrency123!").build(),
                JsonNode.class).getBody().get("data").get("token").asText();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch readyLatch = new CountDownLatch(2);
            CountDownLatch startLatch = new CountDownLatch(1);

            Future<ResponseEntity<JsonNode>> whoamiFuture = executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await(5, TimeUnit.SECONDS);
                return restTemplate.exchange("/api/users/me", HttpMethod.GET,
                        new HttpEntity<>(createAuthHeaders(accessToken)), JsonNode.class);
            });

            Future<ResponseEntity<JsonNode>> deleteFuture = executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await(5, TimeUnit.SECONDS);
                return restTemplate.exchange("/api/users/" + userId, HttpMethod.DELETE,
                        new HttpEntity<>(createAuthHeaders(adminToken)), JsonNode.class);
            });

            assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();

            ResponseEntity<JsonNode> whoamiRes = whoamiFuture.get(15, TimeUnit.SECONDS);
            ResponseEntity<JsonNode> deleteRes = deleteFuture.get(15, TimeUnit.SECONDS);

            assertThat(deleteRes.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(whoamiRes.getStatusCode()).isIn(HttpStatus.OK, HttpStatus.UNAUTHORIZED, HttpStatus.NOT_FOUND);

            // After delete completes, subsequent whoami must always be rejected
            assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                    new HttpEntity<>(createAuthHeaders(accessToken)), JsonNode.class).getStatusCode())
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("C10 - Concurrency Update Profile vs Delete User: deleted user cannot remain active or be modified after delete")
    void updateProfileAndDeleteUser_ConcurrentRequests_SerializedWithUserXLock() throws Exception {
        String adminToken = createAdminAndGetToken("admin_c10_update_delete");
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 3; round++) {
                String username = "c10_user_" + round;
                SignUpRequest signUp = SignUpRequest.builder()
                        .name("C10 User " + round)
                        .userName(username)
                        .email(username + "@example.com")
                        .password("Concurrency123!")
                        .build();
                Integer userId = restTemplate.postForEntity("/api/auth/signup", signUp, JsonNode.class)
                        .getBody().get("data").get("id").asInt();
                String accessToken = restTemplate.postForEntity("/api/auth/signin",
                        SignInRequest.builder().userName(username).password("Concurrency123!").build(),
                        JsonNode.class).getBody().get("data").get("token").asText();

                CountDownLatch readyLatch = new CountDownLatch(2);
                CountDownLatch startLatch = new CountDownLatch(1);

                UserRequestDto updateReq = UserRequestDto.builder()
                        .name("Updated C10 " + round)
                        .userName(username)
                        .email(username + "@example.com")
                        .build();

                Future<ResponseEntity<JsonNode>> updateFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.exchange("/api/users/me", HttpMethod.PUT,
                            new HttpEntity<>(updateReq, createAuthHeaders(accessToken)), JsonNode.class);
                });

                Future<ResponseEntity<JsonNode>> deleteFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.exchange("/api/users/" + userId, HttpMethod.DELETE,
                            new HttpEntity<>(createAuthHeaders(adminToken)), JsonNode.class);
                });

                assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
                startLatch.countDown();

                ResponseEntity<JsonNode> updateRes = updateFuture.get(15, TimeUnit.SECONDS);
                ResponseEntity<JsonNode> deleteRes = deleteFuture.get(15, TimeUnit.SECONDS);

                assertThat(deleteRes.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(updateRes.getStatusCode()).isIn(HttpStatus.OK, HttpStatus.NOT_FOUND, HttpStatus.UNAUTHORIZED);

                User finalUser = userRepository.findById(userId).orElseThrow();
                assertThat(finalUser.isDeleted()).isTrue();
            }
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("C12 - Concurrency Restore User vs Delete User: zero deadlock, consistent DB state, old sessions stay revoked")
    void restoreAndDeleteUser_ConcurrentRequests_ConsistentStateAndOldSessionsRevoked() throws Exception {
        String adminToken = createAdminAndGetToken("admin_c12_restore_delete");
        SignUpRequest signUp = SignUpRequest.builder()
                .name("C12 User")
                .userName("c12_restore_delete")
                .email("c12_restore_delete@example.com")
                .password("Concurrency123!")
                .build();
        Integer userId = restTemplate.postForEntity("/api/auth/signup", signUp, JsonNode.class)
                .getBody().get("data").get("id").asInt();
        String oldRt = restTemplate.postForEntity("/api/auth/signin",
                SignInRequest.builder().userName("c12_restore_delete").password("Concurrency123!").build(),
                JsonNode.class).getBody().get("data").get("refreshToken").asText();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch readyLatch = new CountDownLatch(2);
            CountDownLatch startLatch = new CountDownLatch(1);

            Future<ResponseEntity<JsonNode>> deleteFuture = executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await(5, TimeUnit.SECONDS);
                return restTemplate.exchange("/api/users/" + userId, HttpMethod.DELETE,
                        new HttpEntity<>(createAuthHeaders(adminToken)), JsonNode.class);
            });

            Future<ResponseEntity<JsonNode>> restoreFuture = executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await(5, TimeUnit.SECONDS);
                return restTemplate.exchange("/api/users/" + userId + "/restore", HttpMethod.PUT,
                        new HttpEntity<>(createAuthHeaders(adminToken)), JsonNode.class);
            });

            assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();

            ResponseEntity<JsonNode> deleteRes = deleteFuture.get(15, TimeUnit.SECONDS);
            ResponseEntity<JsonNode> restoreRes = restoreFuture.get(15, TimeUnit.SECONDS);

            assertThat(deleteRes.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(restoreRes.getStatusCode()).isEqualTo(HttpStatus.OK);

            // Even if restore committed after delete, old refresh token revoked by delete must NEVER become valid again
            assertThat(restTemplate.postForEntity("/api/auth/refresh",
                    new RefreshTokenRequest(oldRt), JsonNode.class).getStatusCode())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("C13 - Concurrency Restore User vs Sign In: serialized cleanly and post-restore sign-in always succeeds")
    void restoreAndSignIn_ConcurrentRequests_SerializedAndPostRestoreSignInSucceeds() throws Exception {
        String adminToken = createAdminAndGetToken("admin_c13_restore_signin");
        SignUpRequest signUp = SignUpRequest.builder()
                .name("C13 User")
                .userName("c13_restore_signin")
                .email("c13_restore_signin@example.com")
                .password("Concurrency123!")
                .build();
        Integer userId = restTemplate.postForEntity("/api/auth/signup", signUp, JsonNode.class)
                .getBody().get("data").get("id").asInt();

        // Soft-delete first
        assertThat(restTemplate.exchange("/api/users/" + userId, HttpMethod.DELETE,
                new HttpEntity<>(createAuthHeaders(adminToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch readyLatch = new CountDownLatch(2);
            CountDownLatch startLatch = new CountDownLatch(1);

            Future<ResponseEntity<JsonNode>> restoreFuture = executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await(5, TimeUnit.SECONDS);
                return restTemplate.exchange("/api/users/" + userId + "/restore", HttpMethod.PUT,
                        new HttpEntity<>(createAuthHeaders(adminToken)), JsonNode.class);
            });

            Future<ResponseEntity<JsonNode>> signInFuture = executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await(5, TimeUnit.SECONDS);
                return restTemplate.postForEntity("/api/auth/signin",
                        SignInRequest.builder().userName("c13_restore_signin").password("Concurrency123!").build(),
                        JsonNode.class);
            });

            assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();

            ResponseEntity<JsonNode> restoreRes = restoreFuture.get(15, TimeUnit.SECONDS);
            ResponseEntity<JsonNode> signInRes = signInFuture.get(15, TimeUnit.SECONDS);

            assertThat(restoreRes.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(signInRes.getStatusCode()).isIn(HttpStatus.OK, HttpStatus.UNAUTHORIZED);

            // After restore completes, fresh sign-in must succeed
            assertThat(restTemplate.postForEntity("/api/auth/signin",
                    SignInRequest.builder().userName("c13_restore_signin").password("Concurrency123!").build(),
                    JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("C14 - Concurrent User Updates (admin updateUser vs user updateCurrentUser): serialized cleanly with zero errors")
    void updateUserAndUpdateCurrentUser_ConcurrentRequests_SerializedWithoutErrors() throws Exception {
        String adminToken = createAdminAndGetToken("admin_c14_concurrent_update");
        SignUpRequest signUp = SignUpRequest.builder()
                .name("C14 Initial")
                .userName("c14_concurrent_user")
                .email("c14_concurrent_user@example.com")
                .password("Concurrency123!")
                .build();
        Integer userId = restTemplate.postForEntity("/api/auth/signup", signUp, JsonNode.class)
                .getBody().get("data").get("id").asInt();
        String userToken = restTemplate.postForEntity("/api/auth/signin",
                SignInRequest.builder().userName("c14_concurrent_user").password("Concurrency123!").build(),
                JsonNode.class).getBody().get("data").get("token").asText();

        int threadCount = 4;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        try {
            CountDownLatch readyLatch = new CountDownLatch(threadCount);
            CountDownLatch startLatch = new CountDownLatch(1);
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();

            for (int i = 0; i < threadCount; i++) {
                final int idx = i;
                final boolean asAdmin = (i % 2 == 0);
                futures.add(executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    UserRequestDto req = UserRequestDto.builder()
                            .name("C14 Name " + idx)
                            .userName("c14_concurrent_user")
                            .email("c14_concurrent_user@example.com")
                            .build();
                    if (asAdmin) {
                        return restTemplate.exchange("/api/users/" + userId, HttpMethod.PUT,
                                new HttpEntity<>(req, createAuthHeaders(adminToken)), JsonNode.class);
                    }
                    return restTemplate.exchange("/api/users/me", HttpMethod.PUT,
                            new HttpEntity<>(req, createAuthHeaders(userToken)), JsonNode.class);
                }));
            }

            assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();

            for (Future<ResponseEntity<JsonNode>> future : futures) {
                ResponseEntity<JsonNode> res = future.get(15, TimeUnit.SECONDS);
                assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
            }

            User finalUser = userRepository.findById(userId).orElseThrow();
            assertThat(finalUser.getName()).startsWith("C14 Name ");
            assertThat(finalUser.isDeleted()).isFalse();
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("Change User Roles E2E: revokes active sessions and enforces updated authorization on re-login")
    void changeUserRoles_DemoteAdminToUser_RevokesSessionsAndEnforcesNewRole() {
        String superAdminToken = createAdminAndGetToken("super_admin_role_e2e");
        String targetAdminToken = createAdminAndGetToken("target_admin_e2e");
        User targetAdmin = userRepository.findByUserName("target_admin_e2e").orElseThrow();

        String targetRt = restTemplate.postForEntity("/api/auth/signin",
                SignInRequest.builder().userName("target_admin_e2e").password("AdminPass123!").build(),
                JsonNode.class).getBody().get("data").get("refreshToken").asText();

        ChangeUserRolesRequest demoteReq = ChangeUserRolesRequest.builder()
                .roles(Set.of("USER"))
                .build();
        ResponseEntity<JsonNode> changeRes = restTemplate.exchange(
                "/api/users/" + targetAdmin.getId() + "/roles",
                HttpMethod.PUT,
                new HttpEntity<>(demoteReq, createAuthHeaders(superAdminToken)),
                JsonNode.class
        );
        assertThat(changeRes.getStatusCode()).isEqualTo(HttpStatus.OK);

        // Old AT and RT must be revoked immediately
        assertThat(restTemplate.exchange("/api/users/me", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(targetAdminToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(restTemplate.postForEntity("/api/auth/refresh",
                new RefreshTokenRequest(targetRt), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        // Re-login gets fresh AT with USER role only -> admin endpoint returns 403 Forbidden
        String freshUserToken = restTemplate.postForEntity("/api/auth/signin",
                SignInRequest.builder().userName("target_admin_e2e").password("AdminPass123!").build(),
                JsonNode.class).getBody().get("data").get("token").asText();
        assertThat(restTemplate.exchange("/api/users", HttpMethod.GET,
                new HttpEntity<>(createAuthHeaders(freshUserToken)), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("C11 - Concurrency Change Role vs Delete User: serialized cleanly with zero deadlock")
    void changeUserRolesAndDeleteUser_ConcurrentRequests_SerializedWithoutDeadlock() throws Exception {
        String adminToken = createAdminAndGetToken("admin_c11_role_delete");
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 3; round++) {
                String username = "c11_target_" + round;
                SignUpRequest signUp = SignUpRequest.builder()
                        .name("C11 Target " + round)
                        .userName(username)
                        .email(username + "@example.com")
                        .password("Concurrency123!")
                        .build();
                Integer userId = restTemplate.postForEntity("/api/auth/signup", signUp, JsonNode.class)
                        .getBody().get("data").get("id").asInt();

                CountDownLatch readyLatch = new CountDownLatch(2);
                CountDownLatch startLatch = new CountDownLatch(1);
                ChangeUserRolesRequest promoteReq = ChangeUserRolesRequest.builder()
                        .roles(Set.of("ADMIN"))
                        .build();

                Future<ResponseEntity<JsonNode>> roleFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.exchange("/api/users/" + userId + "/roles", HttpMethod.PUT,
                            new HttpEntity<>(promoteReq, createAuthHeaders(adminToken)), JsonNode.class);
                });

                Future<ResponseEntity<JsonNode>> deleteFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.exchange("/api/users/" + userId, HttpMethod.DELETE,
                            new HttpEntity<>(createAuthHeaders(adminToken)), JsonNode.class);
                });

                assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
                startLatch.countDown();

                ResponseEntity<JsonNode> roleRes = roleFuture.get(15, TimeUnit.SECONDS);
                ResponseEntity<JsonNode> deleteRes = deleteFuture.get(15, TimeUnit.SECONDS);

                assertThat(deleteRes.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(roleRes.getStatusCode()).isIn(HttpStatus.OK, HttpStatus.NOT_FOUND);

                User finalUser = userRepository.findById(userId).orElseThrow();
                assertThat(finalUser.isDeleted()).isTrue();
            }
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("Concurrency Change Role vs Refresh: no rotated refresh token survives role change")
    void changeUserRolesAndRefresh_ConcurrentRequests_NoSessionSurvives() throws Exception {
        String adminToken = createAdminAndGetToken("admin_role_refresh_race");
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 3; round++) {
                String username = "role_refresh_" + round;
                SignUpRequest signUp = SignUpRequest.builder()
                        .name("Role Refresh " + round)
                        .userName(username)
                        .email(username + "@example.com")
                        .password("Concurrency123!")
                        .build();
                Integer userId = restTemplate.postForEntity("/api/auth/signup", signUp, JsonNode.class)
                        .getBody().get("data").get("id").asInt();

                String rt1 = restTemplate.postForEntity("/api/auth/signin",
                        SignInRequest.builder().userName(username).password("Concurrency123!").build(),
                        JsonNode.class).getBody().get("data").get("refreshToken").asText();

                CountDownLatch readyLatch = new CountDownLatch(2);
                CountDownLatch startLatch = new CountDownLatch(1);
                ChangeUserRolesRequest promoteReq = ChangeUserRolesRequest.builder()
                        .roles(Set.of("USER", "ADMIN"))
                        .build();

                Future<ResponseEntity<JsonNode>> refreshFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.postForEntity("/api/auth/refresh",
                            new RefreshTokenRequest(rt1), JsonNode.class);
                });

                Future<ResponseEntity<JsonNode>> roleFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.exchange("/api/users/" + userId + "/roles", HttpMethod.PUT,
                            new HttpEntity<>(promoteReq, createAuthHeaders(adminToken)), JsonNode.class);
                });

                assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
                startLatch.countDown();

                ResponseEntity<JsonNode> refreshRes = refreshFuture.get(15, TimeUnit.SECONDS);
                ResponseEntity<JsonNode> roleRes = roleFuture.get(15, TimeUnit.SECONDS);

                assertThat(roleRes.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(restTemplate.postForEntity("/api/auth/refresh",
                        new RefreshTokenRequest(rt1), JsonNode.class).getStatusCode())
                        .isEqualTo(HttpStatus.BAD_REQUEST);

                if (refreshRes.getStatusCode() == HttpStatus.OK) {
                    String rt2 = refreshRes.getBody().get("data").get("refreshToken").asText();
                    assertThat(restTemplate.postForEntity("/api/auth/refresh",
                            new RefreshTokenRequest(rt2), JsonNode.class).getStatusCode())
                            .isEqualTo(HttpStatus.BAD_REQUEST);
                } else {
                    assertThat(refreshRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                }
            }
        } finally {
            executor.shutdown();
        }
    }
}
