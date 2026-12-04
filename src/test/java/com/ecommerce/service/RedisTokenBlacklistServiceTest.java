package com.ecommerce.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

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
}
