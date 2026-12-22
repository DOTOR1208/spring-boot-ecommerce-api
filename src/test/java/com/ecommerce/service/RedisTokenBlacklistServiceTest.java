package com.ecommerce.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import com.ecommerce.service.impl.RedisTokenBlacklistService;

@ExtendWith(MockitoExtension.class)
class RedisTokenBlacklistServiceTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @InjectMocks
    private RedisTokenBlacklistService blacklistService;

    @Test
    @DisplayName("blacklistToken - Stores JTI in Redis with remaining TTL when valid")
    void blacklistToken_ValidJtiAndTtl_StoresInRedis() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        blacklistService.blacklistToken("jti-123", 60_000L);

        verify(valueOperations).set("auth:blacklist:jti-123", "1", Duration.ofMillis(60_000L));
    }

    @Test
    @DisplayName("blacklistToken - Skips Redis write when TTL is zero or negative")
    void blacklistToken_NonPositiveTtl_SkipsRedis() {
        blacklistService.blacklistToken("jti-123", 0L);

        verify(redisTemplate, never()).opsForValue();
        verify(valueOperations, never()).set(anyString(), anyString(), any(Duration.class));
    }

    @Test
    @DisplayName("isTokenBlacklisted - Returns true when key exists in Redis")
    void isTokenBlacklisted_KeyExists_ReturnsTrue() {
        when(redisTemplate.hasKey("auth:blacklist:jti-123")).thenReturn(true);

        assertTrue(blacklistService.isTokenBlacklisted("jti-123"));
    }

    @Test
    @DisplayName("isTokenBlacklisted - Returns false when key does not exist")
    void isTokenBlacklisted_KeyMissing_ReturnsFalse() {
        when(redisTemplate.hasKey("auth:blacklist:jti-123")).thenReturn(false);

        assertFalse(blacklistService.isTokenBlacklisted("jti-123"));
    }

    @Test
    @DisplayName("updateMinTokenVersion - Executes monotonic SET_MAX Lua script with jwtDuration + clock-skew buffer TTL")
    @SuppressWarnings("unchecked")
    void updateMinTokenVersion_ExecutesMonotonicLuaWithBufferedTtl() {
        ReflectionTestUtils.setField(blacklistService, "jwtDurationSeconds", 900L);
        ReflectionTestUtils.setField(blacklistService, "revocationTtlBufferSeconds", 60L);

        blacklistService.updateMinTokenVersion("alice", 3L);

        verify(redisTemplate).execute(
                any(RedisScript.class),
                eq(Collections.singletonList("auth:min-token-version:alice")),
                eq("3"),
                eq("960000"));
    }

    @Test
    @DisplayName("isTokenVersionRevoked - Returns true when tokenVersion < minTokenVersion")
    void isTokenVersionRevoked_OlderVersion_ReturnsTrue() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("auth:min-token-version:alice")).thenReturn("3");

        assertTrue(blacklistService.isTokenVersionRevoked("alice", 2L));
        assertFalse(blacklistService.isTokenVersionRevoked("alice", 3L));
        assertFalse(blacklistService.isTokenVersionRevoked("alice", 4L));
    }

    @Test
    @DisplayName("revokeFamily - Stores revoked family key in Redis with jwtDuration + clock-skew buffer TTL")
    void revokeFamily_StoresKeyWithBufferedTtl() {
        ReflectionTestUtils.setField(blacklistService, "jwtDurationSeconds", 900L);
        ReflectionTestUtils.setField(blacklistService, "revocationTtlBufferSeconds", 60L);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        blacklistService.revokeFamily("fam-123");

        verify(valueOperations).set(
                "auth:revoked-family:fam-123",
                "1",
                Duration.ofMillis(960_000L));
    }

    @Test
    @DisplayName("isFamilyRevoked - Returns true when family key exists in Redis")
    void isFamilyRevoked_KeyExists_ReturnsTrue() {
        when(redisTemplate.hasKey("auth:revoked-family:fam-123")).thenReturn(true);

        assertTrue(blacklistService.isFamilyRevoked("fam-123"));
        assertFalse(blacklistService.isFamilyRevoked(null));
    }

    @Test
    @DisplayName("TV8: isTokenRevoked (1-RTT MGET) detects JTI blacklist, family revocation, and tokenVersion mismatch")
    void isTokenRevoked_SingleMultiGet_DetectsAllThreeRevocationSignals() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        List<String> expectedKeys = List.of(
                "auth:blacklist:jti-1",
                "auth:revoked-family:fam-1",
                "auth:min-token-version:alice"
        );

        // 1. Clean token
        when(valueOperations.multiGet(expectedKeys)).thenReturn(Arrays.asList(null, null, "2"));
        assertFalse(blacklistService.isTokenRevoked("jti-1", "fam-1", "alice", 2L));

        // 2. Older tokenVersion (tv=1 < min=2)
        assertTrue(blacklistService.isTokenRevoked("jti-1", "fam-1", "alice", 1L));

        // 3. Revoked family
        when(valueOperations.multiGet(expectedKeys)).thenReturn(Arrays.asList(null, "1", null));
        assertTrue(blacklistService.isTokenRevoked("jti-1", "fam-1", "alice", 5L));

        // 4. Blacklisted JTI
        when(valueOperations.multiGet(expectedKeys)).thenReturn(Arrays.asList("1", null, null));
        assertTrue(blacklistService.isTokenRevoked("jti-1", "fam-1", "alice", 5L));
    }
}
