package com.ecommerce.cache;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * Low-level Fail-Open Redis store for product cache entries on {@code ecommerce-redis-cache}.
 * Uses typed JSON serialization via {@link ObjectMapper} (without polymorphic {@code @class} metadata).
 */
@Slf4j
@Component
public class ProductRedisCacheStore {

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final ProductCacheProperties properties;

    public ProductRedisCacheStore(
            @Qualifier("stringRedisTemplate") final StringRedisTemplate redisTemplate,
            final ObjectMapper objectMapper,
            final ProductCacheProperties properties) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    public record MetaCacheLookup(
            CacheValueEnvelope.LookupStatus status,
            ProductMetaCacheDto value) {

        public static MetaCacheLookup hit(final ProductMetaCacheDto dto) {
            return new MetaCacheLookup(CacheValueEnvelope.LookupStatus.HIT, dto);
        }

        public static MetaCacheLookup negativeHit() {
            return new MetaCacheLookup(CacheValueEnvelope.LookupStatus.NEGATIVE_HIT, null);
        }

        public static MetaCacheLookup miss() {
            return new MetaCacheLookup(CacheValueEnvelope.LookupStatus.MISS, null);
        }
    }

    public record ProductCachePair(
            MetaCacheLookup meta,
            Optional<Integer> stock,
            boolean redisAvailable) {

        public static ProductCachePair allMiss() {
            return new ProductCachePair(MetaCacheLookup.miss(), Optional.empty(), true);
        }

        public static ProductCachePair redisUnavailable() {
            return new ProductCachePair(MetaCacheLookup.miss(), Optional.empty(), false);
        }
    }

    /**
     * Retrieves metadata and stock for a single product in 1-RTT {@code MGET}.
     * Fails open to an all-miss result with {@code redisAvailable=false} if Cache Redis is disabled,
     * unreachable, or times out.
     */
    public ProductCachePair getProductPair(final Integer productId) {
        if (!this.properties.isEnabled()) {
            return ProductCachePair.redisUnavailable();
        }
        List<String> keys = ProductCacheKeys.productKeys(productId);
        try {
            List<String> rawValues = this.redisTemplate.opsForValue().multiGet(keys);
            if (rawValues == null || rawValues.size() < 2) {
                return ProductCachePair.allMiss();
            }
            MetaCacheLookup metaLookup = decodeMeta(rawValues.get(0), productId);
            Optional<Integer> stockLookup = decodeStock(rawValues.get(1), productId);
            return new ProductCachePair(metaLookup, stockLookup, true);
        } catch (RuntimeException ex) {
            log.warn("Cache Redis MGET failed (fail-open fallback to DB) [productId={}]: {}",
                    productId, ex.getMessage());
            return ProductCachePair.redisUnavailable();
        }
    }

    public void putMeta(final Integer productId, final ProductMetaCacheDto meta, final long ttlMillis) {
        if (!this.properties.isEnabled() || meta == null) {
            return;
        }
        try {
            String json = this.objectMapper.writeValueAsString(meta);
            this.redisTemplate.opsForValue().set(
                    ProductCacheKeys.metaKey(productId),
                    CacheValueEnvelope.encodeValue(json),
                    Duration.ofMillis(ttlMillis)
            );
        } catch (JsonProcessingException ex) {
            log.warn("Failed to serialize product metadata for cache (fail-open) [productId={}]: {}",
                    productId, ex.getMessage());
        } catch (RuntimeException ex) {
            log.warn("Cache Redis PUT meta failed (fail-open) [productId={}]: {}",
                    productId, ex.getMessage());
        }
    }

    public void putNegativeMeta(final Integer productId, final long ttlMillis) {
        if (!this.properties.isEnabled()) {
            return;
        }
        try {
            this.redisTemplate.opsForValue().set(
                    ProductCacheKeys.metaKey(productId),
                    CacheValueEnvelope.NEGATIVE_SENTINEL,
                    Duration.ofMillis(ttlMillis)
            );
        } catch (RuntimeException ex) {
            log.warn("Cache Redis PUT negative sentinel failed (fail-open) [productId={}]: {}",
                    productId, ex.getMessage());
        }
    }

    public void putStock(final Integer productId, final int stock, final long ttlMillis) {
        if (!this.properties.isEnabled()) {
            return;
        }
        try {
            this.redisTemplate.opsForValue().set(
                    ProductCacheKeys.stockKey(productId),
                    CacheValueEnvelope.encodeStock(stock),
                    Duration.ofMillis(ttlMillis)
            );
        } catch (RuntimeException ex) {
            log.warn("Cache Redis PUT stock failed (fail-open) [productId={}]: {}",
                    productId, ex.getMessage());
        }
    }

    // TODO [Tech Debt - Redis Cluster]: switch multi-product UNLINK to slot-grouped or
    // pipelined per-key UNLINK when migrating from standalone Redis to Redis Cluster (TD-010).
    public void evictAll(final Collection<String> keys) {
        if (!this.properties.isEnabled() || keys == null || keys.isEmpty()) {
            return;
        }
        List<String> distinctKeys = keys.stream()
                .filter(k -> k != null && !k.isBlank())
                .distinct()
                .toList();
        if (distinctKeys.isEmpty()) {
            return;
        }
        try {
            this.redisTemplate.unlink(distinctKeys);
        } catch (RuntimeException ex) {
            log.warn("Cache Redis UNLINK failed (fail-open) [keys={}]: {}", distinctKeys, ex.getMessage());
        }
    }

    private MetaCacheLookup decodeMeta(final String raw, final Integer productId) {
        if (raw == null) {
            return MetaCacheLookup.miss();
        }
        if (CacheValueEnvelope.isNegative(raw)) {
            return MetaCacheLookup.negativeHit();
        }
        if (!CacheValueEnvelope.isValue(raw)) {
            log.warn("Unexpected cache metadata envelope format (treating as MISS) [productId={}]", productId);
            return MetaCacheLookup.miss();
        }
        try {
            String json = CacheValueEnvelope.extractPayload(raw);
            ProductMetaCacheDto dto = this.objectMapper.readValue(json, ProductMetaCacheDto.class);
            if (dto == null || dto.id() == null) {
                log.warn("Deserialized null or incomplete product metadata (treating as MISS) [productId={}]", productId);
                return MetaCacheLookup.miss();
            }
            return MetaCacheLookup.hit(dto);
        } catch (JsonProcessingException | IllegalArgumentException ex) {
            log.warn("Corrupted product metadata cache payload (treating as MISS) [productId={}]: {}",
                    productId, ex.getMessage());
            return MetaCacheLookup.miss();
        }
    }

    private Optional<Integer> decodeStock(final String raw, final Integer productId) {
        if (raw == null) {
            return Optional.empty();
        }
        Optional<Integer> parsed = CacheValueEnvelope.parseStock(raw);
        if (parsed.isEmpty()) {
            log.warn("Corrupted product stock cache payload (treating as MISS) [productId={}]", productId);
        }
        return parsed;
    }
}
