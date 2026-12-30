package com.ecommerce.metrics;

import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Component;

import com.ecommerce.cache.CacheCircuitBreaker;
import com.ecommerce.cache.CacheEvictionResult;
import com.ecommerce.cache.CatalogDbBulkhead;
import com.ecommerce.cache.ProductCacheProperties;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * Micrometer metrics for Product Cache-Aside, SingleFlight, Circuit Breaker, Bulkhead, and
 * Public Product Rate Limiter. Mirrors {@link AuthRevocationMetrics} and intentionally avoids
 * high-cardinality tags (such as {@code productId} or client IP).
 */
@Component
public class ProductCacheMetrics {

    private final MeterRegistry meterRegistry;
    private final Counter singleFlightCoalescedCounter;
    private final Counter singleFlightTimeoutCounter;
    private final Counter circuitBreakerShortCircuitCounter;
    private final Counter bulkheadRejectedCounter;
    private final Counter rateLimitRejectedCounter;

    public ProductCacheMetrics(
            final MeterRegistry meterRegistry,
            final CacheCircuitBreaker circuitBreaker,
            final CatalogDbBulkhead dbBulkhead) {
        this.meterRegistry = meterRegistry;

        this.singleFlightCoalescedCounter = Counter.builder("cache.product.singleflight.coalesced.total")
                .description("Total product cache miss requests coalesced as SingleFlight followers")
                .register(meterRegistry);

        this.singleFlightTimeoutCounter = Counter.builder("cache.product.singleflight.timeout.total")
                .description("Total SingleFlight followers that failed fast with 503 due to wait timeout or interrupt")
                .register(meterRegistry);

        this.circuitBreakerShortCircuitCounter = Counter.builder("cache.product.circuit_breaker.short_circuit.total")
                .description("Total Redis cache/rate-limit operations short-circuited in 0ms by CacheCircuitBreaker")
                .register(meterRegistry);

        this.bulkheadRejectedCounter = Counter.builder("cache.product.bulkhead.rejected.total")
                .description("Total catalog DB loads rejected with 503 due to CatalogDbBulkhead saturation")
                .register(meterRegistry);

        this.rateLimitRejectedCounter = Counter.builder("cache.product.rate_limit.rejected.total")
                .description("Total public product catalog requests rejected with HTTP 429 by rate limiter")
                .register(meterRegistry);

        Gauge.builder("cache.product.circuit_breaker.state", circuitBreaker, cb -> cb.getState().getCode())
                .description("Current Cache Redis circuit breaker state code (0=CLOSED, 1=OPEN, 2=HALF_OPEN)")
                .register(meterRegistry);

        Gauge.builder("cache.product.bulkhead.in_flight", dbBulkhead, CatalogDbBulkhead::getInFlightCount)
                .description("Current number of concurrent catalog DB loads holding a CatalogDbBulkhead permit")
                .register(meterRegistry);
    }

    public static ProductCacheMetrics noop() {
        ProductCacheProperties defaults = new ProductCacheProperties();
        return new ProductCacheMetrics(
                new SimpleMeterRegistry(),
                new CacheCircuitBreaker(defaults),
                new CatalogDbBulkhead(defaults)
        );
    }

    public void recordRequestOutcome(final String outcome) {
        Counter.builder("cache.product.requests.total")
                .description("Total product detail lookup outcomes")
                .tag("outcome", outcome)
                .register(this.meterRegistry)
                .increment();
    }

    public void recordSingleFlightCoalesced() {
        this.singleFlightCoalescedCounter.increment();
    }

    public void recordSingleFlightTimeout() {
        this.singleFlightTimeoutCounter.increment();
    }

    public void recordEviction(final String source, final CacheEvictionResult result) {
        if (result == null) {
            return;
        }
        String outcome = switch (result) {
            case EVICTED -> "success";
            case SKIPPED_CIRCUIT_BREAKER -> "skipped_cb";
            case SKIPPED_DISABLED -> "skipped_disabled";
            case ERROR -> "error";
        };
        Counter.builder("cache.product.eviction.total")
                .description("Total product cache eviction attempts by source and outcome")
                .tag("source", source)
                .tag("outcome", outcome)
                .register(this.meterRegistry)
                .increment();
    }

    public void recordCircuitBreakerShortCircuit() {
        this.circuitBreakerShortCircuitCounter.increment();
    }

    public void recordBulkheadRejected() {
        this.bulkheadRejectedCounter.increment();
    }

    public void recordRateLimitRejected() {
        this.rateLimitRejectedCounter.increment();
    }

    public void recordRedisError(final String operation) {
        Counter.builder("cache.product.redis.error.total")
                .description("Total Cache Redis operation failures")
                .tag("operation", operation)
                .register(this.meterRegistry)
                .increment();
    }

    public void recordRedisOperationDuration(final String operation, final long durationNanos) {
        Timer.builder("cache.product.redis.operation.duration")
                .description("Latency of Cache Redis operations")
                .tag("operation", operation)
                .register(this.meterRegistry)
                .record(Math.max(0L, durationNanos), TimeUnit.NANOSECONDS);
    }
}
