package com.ecommerce.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

@DisplayName("RedisCacheConfig Unit Tests")
class RedisCacheConfigTest {

    private final RedisCacheConfig config = new RedisCacheConfig();

    @Test
    @DisplayName("CacheErrorHandler should swallow runtime errors across GET/PUT/EVICT/CLEAR (Fail-Open)")
    void errorHandler_AllOperations_SwallowsErrorsWithoutRethrowing() {
        CacheErrorHandler handler = config.errorHandler();
        assertNotNull(handler);

        Cache cache = mock(Cache.class);
        when(cache.getName()).thenReturn("product");
        RuntimeException redisDown = new RuntimeException("Unable to connect to Redis");

        assertDoesNotThrow(() -> handler.handleCacheGetError(redisDown, cache, 1));
        assertDoesNotThrow(() -> handler.handleCachePutError(redisDown, cache, 1, "value"));
        assertDoesNotThrow(() -> handler.handleCacheEvictError(redisDown, cache, 1));
        assertDoesNotThrow(() -> handler.handleCacheClearError(redisDown, cache));
    }

    @Test
    @DisplayName("authRedisConnectionFactory should configure tight 1500ms command timeout instead of 60s default")
    void authRedisConnectionFactory_ConfiguresExplicitCommandTimeout() {
        LettuceConnectionFactory factory = config.authRedisConnectionFactory("localhost", 6379, 1500L);
        assertEquals(Duration.ofMillis(1500L), factory.getClientConfiguration().getCommandTimeout());
    }
}
