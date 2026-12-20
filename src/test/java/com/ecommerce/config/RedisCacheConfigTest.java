package com.ecommerce.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.interceptor.CacheErrorHandler;

@DisplayName("RedisCacheConfig Fail-Open CacheErrorHandler Unit Tests")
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
}
