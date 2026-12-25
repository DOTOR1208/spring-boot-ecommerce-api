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

import com.ecommerce.model.AuthProjectionStateStatus;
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
    @DisplayName("evaluateTokenStatus - 1-RTT 4-key MGET enforces READY, DEGRADED, epoch presence, and revocation checks")
    void evaluateTokenStatus_Single4KeyMultiGet_AllDecisions() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        List<String> expectedKeys = List.of(
                RedisTokenBlacklistService.PROJECTION_STATE_KEY,
                RedisTokenBlacklistService.PROJECTION_EPOCH_KEY,
                "auth:revoked-family:fam-1",
                "auth:min-token-version:42"
        );

        // 1. READY + valid epoch + clean token -> ALLOWED
        when(valueOperations.multiGet(expectedKeys)).thenReturn(Arrays.asList("READY", "3", null, "2"));
        assertEquals(ProjectionAuthDecision.ALLOWED, blacklistService.evaluateTokenStatus("fam-1", 42, 2L));

        // 2. READY + older tokenVersion (tv=1 < min=2) -> REVOKED
        assertEquals(ProjectionAuthDecision.REVOKED, blacklistService.evaluateTokenStatus("fam-1", 42, 1L));

        // 3. READY + revoked family -> REVOKED
        when(valueOperations.multiGet(expectedKeys)).thenReturn(Arrays.asList("READY", "3", "1", null));
        assertEquals(ProjectionAuthDecision.REVOKED, blacklistService.evaluateTokenStatus("fam-1", 42, 5L));

        // 4. DEGRADED + valid epoch + family miss -> DEGRADED_CHECK_DB
        when(valueOperations.multiGet(expectedKeys)).thenReturn(Arrays.asList("DEGRADED", "3", null, "2"));
        assertEquals(ProjectionAuthDecision.DEGRADED_CHECK_DB, blacklistService.evaluateTokenStatus("fam-1", 42, 2L));

        // 5. Missing epoch (nil) even when state is READY -> UNAVAILABLE_503
        when(valueOperations.multiGet(expectedKeys)).thenReturn(Arrays.asList("READY", null, null, null));
        assertEquals(ProjectionAuthDecision.UNAVAILABLE_503, blacklistService.evaluateTokenStatus("fam-1", 42, 2L));

        // 6. State is REBUILDING -> UNAVAILABLE_503
        when(valueOperations.multiGet(expectedKeys)).thenReturn(Arrays.asList("REBUILDING", "3", null, null));
        assertEquals(ProjectionAuthDecision.UNAVAILABLE_503, blacklistService.evaluateTokenStatus("fam-1", 42, 2L));

        // 7. State is null (flushed Redis) -> UNAVAILABLE_503
        when(valueOperations.multiGet(expectedKeys)).thenReturn(Arrays.asList(null, null, null, null));
        assertEquals(ProjectionAuthDecision.UNAVAILABLE_503, blacklistService.evaluateTokenStatus("fam-1", 42, 2L));

        // 8. Missing mandatory familyId/userId -> REVOKED
        assertEquals(ProjectionAuthDecision.REVOKED, blacklistService.evaluateTokenStatus(null, 42, 2L));
        assertEquals(ProjectionAuthDecision.REVOKED, blacklistService.evaluateTokenStatus("fam-1", null, 2L));
    }

    @Test
    @DisplayName("Fenced projection Lua methods - Execute START, PUBLISH, and TRANSITION scripts with expected keys/args")
    @SuppressWarnings("unchecked")
    void projectionLuaScripts_ExecuteWithExpectedKeysAndArgs() {
        List<String> metaKeys = List.of(
                RedisTokenBlacklistService.PROJECTION_EPOCH_KEY,
                RedisTokenBlacklistService.PROJECTION_STATE_KEY
        );

        when(redisTemplate.execute(any(RedisScript.class), eq(metaKeys), eq("2"))).thenReturn(1L);
        assertTrue(blacklistService.startProjectionRecovery(2L));

        when(redisTemplate.execute(any(RedisScript.class), eq(metaKeys), eq("2"), eq("READY"))).thenReturn(1L);
        assertTrue(blacklistService.publishProjectionState(2L, AuthProjectionStateStatus.READY));

        when(redisTemplate.execute(any(RedisScript.class), eq(metaKeys), eq("2"), eq("READY"), eq("DEGRADED")))
                .thenReturn(0L);
        assertFalse(blacklistService.transitionProjectionState(
                2L, AuthProjectionStateStatus.READY, AuthProjectionStateStatus.DEGRADED));
    }
}
