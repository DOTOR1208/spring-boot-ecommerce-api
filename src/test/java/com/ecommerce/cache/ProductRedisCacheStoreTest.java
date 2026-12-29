package com.ecommerce.cache;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import com.ecommerce.cache.CacheCircuitBreaker.State;
import com.ecommerce.cache.ProductRedisCacheStore.ProductCachePair;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.lettuce.core.RedisCommandExecutionException;

@ExtendWith(MockitoExtension.class)
@DisplayName("ProductRedisCacheStore Unit Tests")
class ProductRedisCacheStoreTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    private ObjectMapper objectMapper;
    private ProductCacheProperties properties;
    private ProductRedisCacheStore store;

    @BeforeEach
    void setUp() {
        this.objectMapper = new ObjectMapper();
        this.properties = new ProductCacheProperties();
        this.store = new ProductRedisCacheStore(this.redisTemplate, this.objectMapper, this.properties);
    }

    @Test
    @DisplayName("putMeta should serialize typed JSON without @class metadata and prefix with V:")
    void putMeta_SerializesTypedJsonWithoutPolymorphicClassField() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        ProductMetaCacheDto meta = new ProductMetaCacheDto(
                10, "Keyboard", "Mechanical", 1010, "Keychron", "Peripherals", 149.5
        );

        store.putMeta(10, meta, 600_000L);

        ArgumentCaptor<String> valueCaptor = ArgumentCaptor.forClass(String.class);
        verify(valueOperations).set(
                eq("cache:product:v1:{10}:meta"),
                valueCaptor.capture(),
                eq(Duration.ofMillis(600_000L))
        );
        String stored = valueCaptor.getValue();
        assertTrue(stored.startsWith("V:"));
        assertFalse(stored.contains("@class"));
        assertTrue(stored.contains("\"name\":\"Keyboard\""));
    }

    @Test
    @DisplayName("getProductPair should decode 1-RTT MGET hit, negative hit, and corrupted payload fallback")
    void getProductPair_DecodesValidNegativeAndCorruptedPayloads() throws Exception {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        ProductMetaCacheDto meta = new ProductMetaCacheDto(
                10, "Keyboard", "Mechanical", 1010, "Keychron", "Peripherals", 149.5
        );
        String rawMeta = CacheValueEnvelope.encodeValue(objectMapper.writeValueAsString(meta));
        when(valueOperations.multiGet(ProductCacheKeys.productKeys(10)))
                .thenReturn(List.of(rawMeta, "V:25"));

        ProductCachePair hitPair = store.getProductPair(10);
        assertEquals(CacheValueEnvelope.LookupStatus.HIT, hitPair.meta().status());
        assertEquals("Keyboard", hitPair.meta().value().name());
        assertEquals(Optional.of(25), hitPair.stock());
        assertTrue(hitPair.redisAvailable());

        when(valueOperations.multiGet(ProductCacheKeys.productKeys(11)))
                .thenReturn(Arrays.asList("N:", null));
        ProductCachePair negativePair = store.getProductPair(11);
        assertEquals(CacheValueEnvelope.LookupStatus.NEGATIVE_HIT, negativePair.meta().status());
        assertEquals(Optional.empty(), negativePair.stock());
        assertTrue(negativePair.redisAvailable());

        when(valueOperations.multiGet(ProductCacheKeys.productKeys(12)))
                .thenReturn(List.of("V:{corrupted-json", "V:NaN"));
        ProductCachePair corruptedPair = store.getProductPair(12);
        assertEquals(CacheValueEnvelope.LookupStatus.MISS, corruptedPair.meta().status());
        assertEquals(Optional.empty(), corruptedPair.stock());
        assertTrue(corruptedPair.redisAvailable());
    }

    @Test
    @DisplayName("All Redis operations should fail-open on RedisConnectionFailureException and QueryTimeoutException")
    void allOperations_WhenRedisFailsOrTimesOut_ShouldFailOpen() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.multiGet(any())).thenThrow(new RedisConnectionFailureException("Redis down"));
        doThrow(new QueryTimeoutException("Redis command timeout"))
                .when(valueOperations).set(any(), any(), any(Duration.class));
        doThrow(new RedisConnectionFailureException("Redis down"))
                .when(redisTemplate).unlink(anyCollection());

        ProductCachePair pair = assertDoesNotThrow(() -> store.getProductPair(1));
        assertEquals(CacheValueEnvelope.LookupStatus.MISS, pair.meta().status());
        assertEquals(Optional.empty(), pair.stock());
        assertFalse(pair.redisAvailable());

        ProductMetaCacheDto meta = new ProductMetaCacheDto(1, "Mouse", null, 100, null, null, 50.0);
        assertDoesNotThrow(() -> store.putMeta(1, meta, 60_000L));
        assertDoesNotThrow(() -> store.putNegativeMeta(1, 30_000L));
        assertDoesNotThrow(() -> store.putStock(1, 5, 60_000L));
        assertDoesNotThrow(() -> store.evictAll(List.of("cache:product:v1:{1}:stock")));
    }

    @Test
    @DisplayName("evictAll should deduplicate keys, call unlink once, and return EVICTED")
    void evictAll_DeduplicatesKeysAndCallsUnlink() {
        CacheEvictionResult result = store.evictAll(List.of(
                "cache:product:v1:{1}:stock",
                "cache:product:v1:{1}:stock",
                "cache:product:v1:{2}:stock"
        ));

        assertEquals(CacheEvictionResult.EVICTED, result);
        verify(redisTemplate).unlink(List.of(
                "cache:product:v1:{1}:stock",
                "cache:product:v1:{2}:stock"
        ));
    }

    @Test
    @DisplayName("Should bypass Redis completely when app.cache.product.enabled=false")
    void disabledCache_BypassesRedis() {
        properties.setEnabled(false);

        ProductCachePair pair = store.getProductPair(1);
        store.putMeta(1, new ProductMetaCacheDto(1, "A", null, 1, null, null, 10.0), 1000L);
        store.putNegativeMeta(1, 1000L);
        store.putStock(1, 1, 1000L);
        CacheEvictionResult evictResult = store.evictAll(List.of("cache:product:v1:{1}:meta"));

        assertEquals(CacheValueEnvelope.LookupStatus.MISS, pair.meta().status());
        assertFalse(pair.redisAvailable());
        assertEquals(CacheEvictionResult.SKIPPED_DISABLED, evictResult);
        verifyNoInteractions(redisTemplate);
    }

    @Test
    @DisplayName("R1b: Serialization and command execution errors must NOT trip circuit breaker; 5 transport errors open it and short-circuit")
    void circuitBreaker_DistinguishesSerializationVsTransportAndShortCircuitsWhenOpen() throws Exception {
        ProductCacheProperties cbProps = new ProductCacheProperties();
        cbProps.setCircuitBreakerFailureThreshold(3);
        cbProps.setCircuitBreakerOpenDurationMs(15_000L);
        cbProps.setCircuitBreakerOpenJitterMs(0L);
        Clock fixedClock = Clock.fixed(Instant.ofEpochMilli(50_000L), ZoneOffset.UTC);
        CacheCircuitBreaker cb = new CacheCircuitBreaker(cbProps, fixedClock, () -> 0L);

        // 1. Serialization error must NOT touch Redis or increment CB failure counter
        ObjectMapper failingMapper = mock(ObjectMapper.class);
        when(failingMapper.writeValueAsString(any()))
                .thenThrow(new JsonProcessingException("Serialization boom") { });
        ProductRedisCacheStore mapperFailStore = new ProductRedisCacheStore(redisTemplate, failingMapper, cbProps, cb);
        mapperFailStore.putMeta(1, new ProductMetaCacheDto(1, "A", null, 1, null, null, 10.0), 1000L);
        assertEquals(State.CLOSED, cb.getState());
        assertEquals(0, cb.getConsecutiveFailures());
        verifyNoInteractions(redisTemplate);

        // 2. Corrupted JSON decode & RedisCommandExecutionException must NOT trip CB
        ProductRedisCacheStore cbStore = new ProductRedisCacheStore(redisTemplate, objectMapper, cbProps, cb);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.multiGet(ProductCacheKeys.productKeys(1)))
                .thenReturn(List.of("V:{corrupted", "V:NaN"));
        cbStore.getProductPair(1);
        assertEquals(0, cb.getConsecutiveFailures());

        when(valueOperations.multiGet(ProductCacheKeys.productKeys(2)))
                .thenThrow(new RedisCommandExecutionException("WRONGTYPE"));
        cbStore.getProductPair(2);
        assertEquals(0, cb.getConsecutiveFailures());
        assertEquals(State.CLOSED, cb.getState());

        // 3. Three transport failures trip CB -> OPEN; subsequent calls short-circuit with 0 Redis calls
        when(valueOperations.multiGet(ProductCacheKeys.productKeys(3)))
                .thenThrow(new RedisConnectionFailureException("Redis down"));
        cbStore.getProductPair(3);
        cbStore.getProductPair(3);
        cbStore.getProductPair(3);
        assertEquals(State.OPEN, cb.getState());

        ProductCachePair bypassed = cbStore.getProductPair(3);
        assertFalse(bypassed.redisAvailable());
        CacheEvictionResult skippedEvict = cbStore.evictAll(List.of(ProductCacheKeys.metaKey(3)));
        assertEquals(CacheEvictionResult.SKIPPED_CIRCUIT_BREAKER, skippedEvict);
        verify(valueOperations, times(3)).multiGet(ProductCacheKeys.productKeys(3));
        verify(redisTemplate, times(0)).unlink(anyCollection());
    }
}
