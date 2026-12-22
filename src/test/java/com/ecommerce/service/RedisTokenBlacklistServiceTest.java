package com.ecommerce.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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
    @DisplayName("updateMinTokenVersion - Executes monotonic SET_MAX Lua script keyed by userId with effective TTL")
    @SuppressWarnings("unchecked")
    void updateMinTokenVersion_ExecutesMonotonicLuaKeyedByUserId() {
        ReflectionTestUtils.setField(blacklistService, "jwtDurationSeconds", 900L);
        ReflectionTestUtils.setField(blacklistService, "maxOutstandingJwtDurationSeconds", 1800L);
        ReflectionTestUtils.setField(blacklistService, "revocationTtlBufferSeconds", 60L);

        blacklistService.updateMinTokenVersion(42, 3L);

        // Effective window uses max(900, 1800) + 60 = 1860s = 1,860,000 ms
        assertEquals(1_860_000L, blacklistService.getEffectiveRevocationWindowMillis());
        verify(redisTemplate).execute(
                any(RedisScript.class),
                eq(Collections.singletonList("auth:min-token-version:42")),
                eq("3"),
                eq("1860000"));
    }

    @Test
    @DisplayName("isTokenVersionRevoked - Returns true when tokenVersion < minTokenVersion for userId")
    void isTokenVersionRevoked_OlderVersion_ReturnsTrue() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("auth:min-token-version:42")).thenReturn("3");

        assertTrue(blacklistService.isTokenVersionRevoked(42, 2L));
        assertFalse(blacklistService.isTokenVersionRevoked(42, 3L));
        assertFalse(blacklistService.isTokenVersionRevoked(42, 4L));
    }

    @Test
    @DisplayName("revokeFamily - Executes monotonic TTL Lua script with jwtDuration + clock-skew buffer")
    @SuppressWarnings("unchecked")
    void revokeFamily_ExecutesMonotonicTtlLuaWithBufferedTtl() {
        ReflectionTestUtils.setField(blacklistService, "jwtDurationSeconds", 900L);
        ReflectionTestUtils.setField(blacklistService, "maxOutstandingJwtDurationSeconds", 900L);
        ReflectionTestUtils.setField(blacklistService, "revocationTtlBufferSeconds", 60L);

        blacklistService.revokeFamily("fam-123");

        verify(redisTemplate).execute(
                any(RedisScript.class),
                eq(Collections.singletonList("auth:revoked-family:fam-123")),
                eq("960000"));
    }

    @Test
    @DisplayName("isFamilyRevoked - Returns true when family key exists in Redis")
    void isFamilyRevoked_KeyExists_ReturnsTrue() {
        when(redisTemplate.hasKey("auth:revoked-family:fam-123")).thenReturn(true);

        assertTrue(blacklistService.isFamilyRevoked("fam-123"));
        assertFalse(blacklistService.isFamilyRevoked(null));
    }

    @Test
    @DisplayName("isTokenRevoked - 1-RTT MGET checks family revocation and userId min-token-version (no JTI blacklist)")
    void isTokenRevoked_SingleMultiGet_ChecksFamilyAndUserIdVersionOnly() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        List<String> expectedKeys = List.of(
                "auth:revoked-family:fam-1",
                "auth:min-token-version:42"
        );

        // 1. Clean token
        when(valueOperations.multiGet(expectedKeys)).thenReturn(Arrays.asList(null, "2"));
        assertFalse(blacklistService.isTokenRevoked("fam-1", 42, 2L));

        // 2. Older tokenVersion (tv=1 < min=2)
        assertTrue(blacklistService.isTokenRevoked("fam-1", 42, 1L));

        // 3. Revoked family
        when(valueOperations.multiGet(expectedKeys)).thenReturn(Arrays.asList("1", null));
        assertTrue(blacklistService.isTokenRevoked("fam-1", 42, 5L));

        // 4. Missing mandatory familyId/userId fails closed
        assertTrue(blacklistService.isTokenRevoked(null, 42, 2L));
        assertTrue(blacklistService.isTokenRevoked("fam-1", null, 2L));
    }
}
