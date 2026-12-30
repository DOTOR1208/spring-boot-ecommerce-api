package com.ecommerce.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import com.ecommerce.cache.CacheCircuitBreaker.State;
import com.ecommerce.cache.PublicProductRateLimiter.RateLimitDecision;
import com.ecommerce.metrics.ProductCacheMetrics;

import io.lettuce.core.RedisCommandExecutionException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

@DisplayName("PublicProductRateLimiter Unit Tests (R5)")
class PublicProductRateLimiterTest {

    private StringRedisTemplate redisTemplate;
    private ProductCacheProperties properties;
    private MutableClock clock;
    private CacheCircuitBreaker circuitBreaker;
    private SimpleMeterRegistry meterRegistry;
    private ProductCacheMetrics metrics;
    private PublicProductRateLimiter rateLimiter;

    @BeforeEach
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        properties = new ProductCacheProperties();
        properties.setRateLimitEnabled(true);
        properties.setRateLimitMaxRequests(3L);
        properties.setRateLimitWindowSeconds(60L);
        properties.setCircuitBreakerEnabled(true);
        properties.setCircuitBreakerFailureThreshold(2);
        properties.setCircuitBreakerOpenDurationMs(10_000L);
        properties.setCircuitBreakerOpenJitterMs(0L);

        clock = new MutableClock(100_000L);
        circuitBreaker = new CacheCircuitBreaker(properties, clock, () -> 0L);
        meterRegistry = new SimpleMeterRegistry();
        metrics = new ProductCacheMetrics(meterRegistry, circuitBreaker, new CatalogDbBulkhead(properties));
        rateLimiter = new PublicProductRateLimiter(redisTemplate, properties, circuitBreaker, metrics);
    }

    @Test
    @DisplayName("Allows requests up to limit and reports accurate remaining count")
    @SuppressWarnings("unchecked")
    void evaluate_WithinLimit_ReturnsAllowedAndRemaining() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any()))
                .thenReturn(List.of(1L, 60_000L))
                .thenReturn(List.of(3L, 45_000L));

        RateLimitDecision first = rateLimiter.evaluate("198.51.100.1");
        RateLimitDecision third = rateLimiter.evaluate("198.51.100.1");

        assertThat(first.allowed()).isTrue();
        assertThat(first.failOpen()).isFalse();
        assertThat(first.limit()).isEqualTo(3L);
        assertThat(first.remaining()).isEqualTo(2L);

        assertThat(third.allowed()).isTrue();
        assertThat(third.remaining()).isZero();
        assertThat(circuitBreaker.getState()).isEqualTo(State.CLOSED);
        assertThat(circuitBreaker.getConsecutiveFailures()).isZero();
    }

    @Test
    @DisplayName("HTTP 429 rejection records Redis transport SUCCESS (never trips CircuitBreaker) and increments rejected metric")
    @SuppressWarnings("unchecked")
    void evaluate_ExceedsLimit_ReturnsRejectedWithCeilRetryAfter_AndRecordsCbSuccess() {
        // Seed 1 prior failure so we verify 429 resets consecutiveFailures to 0
        circuitBreaker.recordFailure(CacheCircuitBreaker.Permission.ALLOW);
        assertThat(circuitBreaker.getConsecutiveFailures()).isEqualTo(1);

        when(redisTemplate.execute(any(RedisScript.class), anyList(), any()))
                .thenReturn(List.of(4L, 12_100L));

        RateLimitDecision decision = rateLimiter.evaluate("198.51.100.2");

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.failOpen()).isFalse();
        assertThat(decision.limit()).isEqualTo(3L);
        assertThat(decision.remaining()).isZero();
        assertThat(decision.retryAfterSeconds()).isEqualTo(13L);
        assertThat(circuitBreaker.getState()).isEqualTo(State.CLOSED);
        assertThat(circuitBreaker.getConsecutiveFailures()).isZero();
        assertThat(meterRegistry.get("cache.product.rate_limit.rejected.total").counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Transport failure fails open, trips shared CircuitBreaker, and short-circuits 0ms while OPEN")
    @SuppressWarnings("unchecked")
    void evaluate_TransportFailureTripsCircuitBreaker_AndShortCircuitsOpen() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any()))
                .thenThrow(new RedisConnectionFailureException("Redis unreachable"));

        RateLimitDecision d1 = rateLimiter.evaluate("198.51.100.3");
        RateLimitDecision d2 = rateLimiter.evaluate("198.51.100.3");
        RateLimitDecision d3 = rateLimiter.evaluate("198.51.100.3");

        assertThat(d1.allowed()).isTrue();
        assertThat(d1.failOpen()).isTrue();
        assertThat(d2.allowed()).isTrue();
        assertThat(d2.failOpen()).isTrue();
        assertThat(d3.allowed()).isTrue();
        assertThat(d3.failOpen()).isTrue();

        assertThat(circuitBreaker.getState()).isEqualTo(State.OPEN);
        // 3rd call must be short-circuited in 0ms without hitting Redis
        verify(redisTemplate, times(2)).execute(any(RedisScript.class), anyList(), any());
        assertThat(meterRegistry.get("cache.product.circuit_breaker.short_circuit.total").counter().count())
                .isEqualTo(1.0);
        assertThat(meterRegistry.get("cache.product.redis.error.total").tag("operation", "rate_limit")
                .counter().count()).isEqualTo(2.0);
    }

    @Test
    @DisplayName("Non-transport Redis command error fails open and releases HALF_OPEN probe without tripping breaker")
    @SuppressWarnings("unchecked")
    void evaluate_NonTransportCommandError_ReleasesHalfOpenProbe() {
        // Trip CB to OPEN, then advance clock so next call enters HALF_OPEN as probe
        circuitBreaker.recordFailure(CacheCircuitBreaker.Permission.ALLOW);
        circuitBreaker.recordFailure(CacheCircuitBreaker.Permission.ALLOW);
        assertThat(circuitBreaker.getState()).isEqualTo(State.OPEN);
        clock.advanceMillis(10_000L);

        when(redisTemplate.execute(any(RedisScript.class), anyList(), any()))
                .thenThrow(new RedisCommandExecutionException("WRONGTYPE"));

        RateLimitDecision decision = rateLimiter.evaluate("198.51.100.4");

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.failOpen()).isTrue();
        assertThat(circuitBreaker.getState()).isEqualTo(State.HALF_OPEN);
        assertThat(circuitBreaker.isProbeInFlight()).isFalse();
    }

    @Test
    @DisplayName("When rate limiting is disabled, returns fail-open with zero Redis interactions")
    @SuppressWarnings("unchecked")
    void evaluate_Disabled_SkipsRedis() {
        properties.setRateLimitEnabled(false);

        RateLimitDecision decision = rateLimiter.evaluate("198.51.100.5");

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.failOpen()).isTrue();
        verify(redisTemplate, never()).execute(any(RedisScript.class), anyList(), any());
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        private MutableClock(final long initialMillis) {
            this.millis = new AtomicLong(initialMillis);
        }

        void advanceMillis(final long delta) {
            this.millis.addAndGet(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(this.millis.get());
        }

        @Override
        public long millis() {
            return this.millis.get();
        }
    }
}
