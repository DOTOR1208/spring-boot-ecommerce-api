package com.ecommerce.cache;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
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

import com.ecommerce.cache.ProductRedisCacheStore.ProductCachePair;
import com.fasterxml.jackson.databind.ObjectMapper;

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
    @DisplayName("evictAll should deduplicate keys and call unlink once")
    void evictAll_DeduplicatesKeysAndCallsUnlink() {
        store.evictAll(List.of(
                "cache:product:v1:{1}:stock",
                "cache:product:v1:{1}:stock",
                "cache:product:v1:{2}:stock"
        ));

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
        store.evictAll(List.of("cache:product:v1:{1}:meta"));

        assertEquals(CacheValueEnvelope.LookupStatus.MISS, pair.meta().status());
        assertFalse(pair.redisAvailable());
        verifyNoInteractions(redisTemplate);
    }
}
