package com.ecommerce.cache;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.ecommerce.cache.CacheCircuitBreaker.Permission;
import com.ecommerce.metrics.ProductCacheMetrics;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * Low-level Fail-Open Redis store for product cache entries on {@code ecommerce-redis-cache}.
 *
 * <p>Uses typed JSON serialization via {@link ObjectMapper} (without polymorphic {@code @class} metadata)
 * and guards every Redis transport command with the shared {@link CacheCircuitBreaker}. JSON
 * serialization/deserialization runs strictly outside the breaker's transport-failure boundary.
 */
@Slf4j
@Component
public class ProductRedisCacheStore {

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final ProductCacheProperties properties;
    private final CacheCircuitBreaker circuitBreaker;
    private final ProductCacheMetrics metrics;

    @Autowired
    public ProductRedisCacheStore(
            @Qualifier("stringRedisTemplate") final StringRedisTemplate redisTemplate,
            final ObjectMapper objectMapper,
            final ProductCacheProperties properties,
            final CacheCircuitBreaker circuitBreaker,
            final ProductCacheMetrics metrics) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.circuitBreaker = circuitBreaker;
        this.metrics = metrics != null ? metrics : ProductCacheMetrics.noop();
    }

    public ProductRedisCacheStore(
            final StringRedisTemplate redisTemplate,
            final ObjectMapper objectMapper,
            final ProductCacheProperties properties,
            final CacheCircuitBreaker circuitBreaker) {
        this(redisTemplate, objectMapper, properties, circuitBreaker, ProductCacheMetrics.noop());
    }

    public ProductRedisCacheStore(
            final StringRedisTemplate redisTemplate,
            final ObjectMapper objectMapper,
            final ProductCacheProperties properties) {
        this(redisTemplate, objectMapper, properties, new CacheCircuitBreaker(properties), ProductCacheMetrics.noop());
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
     * Short-circuits in 0ms when the shared {@link CacheCircuitBreaker} is OPEN, and fails open
     * with {@code redisAvailable=false} if Cache Redis is disabled, unreachable, or times out.
     */
    public ProductCachePair getProductPair(final Integer productId) {
        if (!this.properties.isEnabled()) {
            return ProductCachePair.redisUnavailable();
        }
        Permission permission = this.circuitBreaker.tryAcquirePermission();
        if (permission == Permission.REJECT) {
            this.metrics.recordCircuitBreakerShortCircuit();
            return ProductCachePair.redisUnavailable();
        }

        List<String> keys = ProductCacheKeys.productKeys(productId);
        List<String> rawValues;
        long startNanos = System.nanoTime();
        boolean settled = false;
        try {
            rawValues = this.redisTemplate.opsForValue().multiGet(keys);
            // Record Redis transport success BEFORE payload decoding so corrupted JSON never trips CB
            this.circuitBreaker.recordSuccess(permission);
            settled = true;
            this.metrics.recordRedisOperationDuration("mget", System.nanoTime() - startNanos);
        } catch (RuntimeException ex) {
            settleFailure(permission, ex);
            settled = true;
            this.metrics.recordRedisError("mget");
            this.metrics.recordRedisOperationDuration("mget", System.nanoTime() - startNanos);
            log.warn("Cache Redis MGET failed (fail-open fallback to DB) [productId={}]: {}",
                    productId, ex.getMessage());
            return ProductCachePair.redisUnavailable();
        } finally {
            if (!settled) {
                this.circuitBreaker.releaseProbe(permission);
            }
        }

        if (rawValues == null || rawValues.size() < 2) {
            return ProductCachePair.allMiss();
        }
        MetaCacheLookup metaLookup = decodeMeta(rawValues.get(0), productId);
        Optional<Integer> stockLookup = decodeStock(rawValues.get(1), productId);
        return new ProductCachePair(metaLookup, stockLookup, true);
    }

    public void putMeta(final Integer productId, final ProductMetaCacheDto meta, final long ttlMillis) {
        if (!this.properties.isEnabled() || meta == null) {
            return;
        }
        // Serialize strictly BEFORE acquiring CB permission so JsonProcessingException never touches CB
        String encoded;
        try {
            encoded = CacheValueEnvelope.encodeValue(this.objectMapper.writeValueAsString(meta));
        } catch (JsonProcessingException ex) {
            log.warn("Failed to serialize product metadata for cache (fail-open) [productId={}]: {}",
                    productId, ex.getMessage());
            return;
        }
        executeRedisWrite(
                () -> this.redisTemplate.opsForValue().set(
                        ProductCacheKeys.metaKey(productId),
                        encoded,
                        Duration.ofMillis(ttlMillis)),
                "put_meta",
                "PUT meta [productId=" + productId + "]"
        );
    }

    public void putNegativeMeta(final Integer productId, final long ttlMillis) {
        if (!this.properties.isEnabled()) {
            return;
        }
        executeRedisWrite(
                () -> this.redisTemplate.opsForValue().set(
                        ProductCacheKeys.metaKey(productId),
                        CacheValueEnvelope.NEGATIVE_SENTINEL,
                        Duration.ofMillis(ttlMillis)),
                "put_negative",
                "PUT negative sentinel [productId=" + productId + "]"
        );
    }

    public void putStock(final Integer productId, final int stock, final long ttlMillis) {
        if (!this.properties.isEnabled()) {
            return;
        }
        executeRedisWrite(
                () -> this.redisTemplate.opsForValue().set(
                        ProductCacheKeys.stockKey(productId),
                        CacheValueEnvelope.encodeStock(stock),
                        Duration.ofMillis(ttlMillis)),
                "put_stock",
                "PUT stock [productId=" + productId + "]"
        );
    }

    // TODO [Tech Debt - Redis Cluster]: switch multi-product UNLINK to slot-grouped or
    // pipelined per-key UNLINK when migrating from standalone Redis to Redis Cluster (TD-010).
    public CacheEvictionResult evictAll(final Collection<String> keys) {
        if (!this.properties.isEnabled()) {
            return CacheEvictionResult.SKIPPED_DISABLED;
        }
        if (keys == null || keys.isEmpty()) {
            return CacheEvictionResult.EVICTED;
        }
        List<String> distinctKeys = keys.stream()
                .filter(k -> k != null && !k.isBlank())
                .distinct()
                .toList();
        if (distinctKeys.isEmpty()) {
            return CacheEvictionResult.EVICTED;
        }

        Permission permission = this.circuitBreaker.tryAcquirePermission();
        if (permission == Permission.REJECT) {
            this.metrics.recordCircuitBreakerShortCircuit();
            return CacheEvictionResult.SKIPPED_CIRCUIT_BREAKER;
        }
        long startNanos = System.nanoTime();
        boolean settled = false;
        try {
            this.redisTemplate.unlink(distinctKeys);
            this.circuitBreaker.recordSuccess(permission);
            settled = true;
            this.metrics.recordRedisOperationDuration("evict", System.nanoTime() - startNanos);
            return CacheEvictionResult.EVICTED;
        } catch (RuntimeException ex) {
            settleFailure(permission, ex);
            settled = true;
            this.metrics.recordRedisError("evict");
            this.metrics.recordRedisOperationDuration("evict", System.nanoTime() - startNanos);
            log.warn("Cache Redis UNLINK failed (fail-open) [keys={}]: {}", distinctKeys, ex.getMessage());
            return CacheEvictionResult.ERROR;
        } finally {
            if (!settled) {
                this.circuitBreaker.releaseProbe(permission);
            }
        }
    }

    private void executeRedisWrite(
            final Runnable redisCommand,
            final String operationTag,
            final String description) {
        Permission permission = this.circuitBreaker.tryAcquirePermission();
        if (permission == Permission.REJECT) {
            this.metrics.recordCircuitBreakerShortCircuit();
            return;
        }
        long startNanos = System.nanoTime();
        boolean settled = false;
        try {
            redisCommand.run();
            this.circuitBreaker.recordSuccess(permission);
            settled = true;
            this.metrics.recordRedisOperationDuration(operationTag, System.nanoTime() - startNanos);
        } catch (RuntimeException ex) {
            settleFailure(permission, ex);
            settled = true;
            this.metrics.recordRedisError(operationTag);
            this.metrics.recordRedisOperationDuration(operationTag, System.nanoTime() - startNanos);
            log.warn("Cache Redis {} failed (fail-open): {}", description, ex.getMessage());
        } finally {
            if (!settled) {
                this.circuitBreaker.releaseProbe(permission);
            }
        }
    }

    private void settleFailure(final Permission permission, final RuntimeException ex) {
        if (CacheCircuitBreaker.isTransportFailure(ex)) {
            this.circuitBreaker.recordFailure(permission);
        } else {
            this.circuitBreaker.releaseProbe(permission);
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
