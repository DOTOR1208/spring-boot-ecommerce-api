package com.ecommerce.cache;

import java.util.Collections;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import com.ecommerce.cache.CacheCircuitBreaker.Permission;
import com.ecommerce.metrics.ProductCacheMetrics;

import lombok.extern.slf4j.Slf4j;

/**
 * Redis-backed Fixed-Window rate limiter for public product catalog endpoints ({@code GET /api/products/**}).
 *
 * <p>Uses a 7-line self-healing Lua script on {@code ecommerce-redis-cache} so key increment and TTL
 * initialization/repair happen atomically (a crash between {@code INCR} and {@code PEXPIRE} can never
 * leave an immortal rate-limit key).
 *
 * <p>Shares the single {@link CacheCircuitBreaker} with {@link ProductRedisCacheStore}:
 * <ul>
 *     <li>Transport/connectivity failures report {@link CacheCircuitBreaker#recordFailure(Permission)}
 *         and fail open so legitimate traffic continues via MySQL + SingleFlight + Bulkhead.</li>
 *     <li>Exceeding the rate limit (HTTP 429) is a healthy Redis response and reports
 *         {@link CacheCircuitBreaker#recordSuccess(Permission)}.</li>
 *     <li>When the circuit breaker is {@code OPEN}, evaluation short-circuits fail-open in 0ms.</li>
 * </ul>
 */
@Slf4j
@Component
public class PublicProductRateLimiter {

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> FIXED_WINDOW_SCRIPT = new DefaultRedisScript<>(
            "local current = redis.call('INCR', KEYS[1]) "
                    + "local ttl = redis.call('PTTL', KEYS[1]) "
                    + "if ttl < 0 then "
                    + "  redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[1])) "
                    + "  ttl = tonumber(ARGV[1]) "
                    + "end "
                    + "return {current, ttl}",
            List.class
    );

    private final StringRedisTemplate redisTemplate;
    private final ProductCacheProperties properties;
    private final CacheCircuitBreaker circuitBreaker;
    private final ProductCacheMetrics metrics;

    @Autowired
    public PublicProductRateLimiter(
            @Qualifier("stringRedisTemplate") final StringRedisTemplate redisTemplate,
            final ProductCacheProperties properties,
            final CacheCircuitBreaker circuitBreaker,
            final ProductCacheMetrics metrics) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
        this.circuitBreaker = circuitBreaker;
        this.metrics = metrics;
    }

    public PublicProductRateLimiter(
            final StringRedisTemplate redisTemplate,
            final ProductCacheProperties properties,
            final CacheCircuitBreaker circuitBreaker) {
        this(redisTemplate, properties, circuitBreaker, ProductCacheMetrics.noop());
    }

    public record RateLimitDecision(
            boolean allowed,
            long limit,
            long remaining,
            long retryAfterSeconds,
            boolean failOpen) {

        public static RateLimitDecision allowed(final long limit, final long remaining) {
            return new RateLimitDecision(true, limit, Math.max(0L, remaining), 0L, false);
        }

        public static RateLimitDecision rejected(final long limit, final long retryAfterSeconds) {
            return new RateLimitDecision(false, limit, 0L, Math.max(1L, retryAfterSeconds), false);
        }

        public static RateLimitDecision allowedFailOpen(final long limit) {
            return new RateLimitDecision(true, limit, limit, 0L, true);
        }
    }

    public RateLimitDecision evaluate(final String clientKey) {
        return evaluate(
                clientKey,
                Math.max(1L, this.properties.getRateLimitMaxRequests()),
                Math.max(1L, this.properties.getRateLimitWindowSeconds())
        );
    }

    public RateLimitDecision evaluate(
            final String clientKey,
            final long maxRequests,
            final long windowSeconds) {
        long limit = Math.max(1L, maxRequests);
        long windowMillis = Math.max(1L, windowSeconds) * 1000L;

        if (!this.properties.isRateLimitEnabled()) {
            return RateLimitDecision.allowedFailOpen(limit);
        }

        Permission permission = this.circuitBreaker.tryAcquirePermission();
        if (permission == Permission.REJECT) {
            this.metrics.recordCircuitBreakerShortCircuit();
            return RateLimitDecision.allowedFailOpen(limit);
        }

        String redisKey = ProductCacheKeys.rateLimitKey(clientKey);
        List<?> rawResult;
        long startNanos = System.nanoTime();
        boolean settled = false;
        try {
            rawResult = this.redisTemplate.execute(
                    FIXED_WINDOW_SCRIPT,
                    Collections.singletonList(redisKey),
                    String.valueOf(windowMillis)
            );
            // Both allowed and HTTP 429 decisions prove Redis transport is healthy
            this.circuitBreaker.recordSuccess(permission);
            settled = true;
            this.metrics.recordRedisOperationDuration("rate_limit", System.nanoTime() - startNanos);
        } catch (RuntimeException ex) {
            if (CacheCircuitBreaker.isTransportFailure(ex)) {
                this.circuitBreaker.recordFailure(permission);
            } else {
                this.circuitBreaker.releaseProbe(permission);
            }
            settled = true;
            this.metrics.recordRedisError("rate_limit");
            this.metrics.recordRedisOperationDuration("rate_limit", System.nanoTime() - startNanos);
            log.warn("Product rate-limit Redis Lua failed (fail-open): {}", ex.getMessage());
            return RateLimitDecision.allowedFailOpen(limit);
        } finally {
            if (!settled) {
                this.circuitBreaker.releaseProbe(permission);
            }
        }

        if (rawResult == null || rawResult.size() < 2) {
            log.warn("Unexpected empty response from product rate-limit Lua script (fail-open)");
            return RateLimitDecision.allowedFailOpen(limit);
        }

        long currentCount = parseLong(rawResult.get(0), 0L);
        long remainingTtlMs = parseLong(rawResult.get(1), windowMillis);

        if (currentCount > limit) {
            long retryAfterSeconds = Math.max(1L, (remainingTtlMs + 999L) / 1000L);
            this.metrics.recordRateLimitRejected();
            return RateLimitDecision.rejected(limit, retryAfterSeconds);
        }

        long remaining = Math.max(0L, limit - currentCount);
        return RateLimitDecision.allowed(limit, remaining);
    }

    private long parseLong(final Object value, final long fallback) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String str) {
            try {
                return Long.parseLong(str);
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }
}
