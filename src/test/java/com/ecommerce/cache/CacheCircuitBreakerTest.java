package com.ecommerce.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.PoolException;

import com.ecommerce.cache.CacheCircuitBreaker.Permission;
import com.ecommerce.cache.CacheCircuitBreaker.State;
import com.fasterxml.jackson.core.JsonParseException;

import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisCommandTimeoutException;
import io.lettuce.core.RedisConnectionException;

@DisplayName("CacheCircuitBreaker Unit & Concurrency Tests")
class CacheCircuitBreakerTest {

    private MutableClock clock;
    private ProductCacheProperties properties;
    private CacheCircuitBreaker breaker;

    @BeforeEach
    void setUp() {
        this.clock = new MutableClock(100_000L);
        this.properties = new ProductCacheProperties();
        this.properties.setCircuitBreakerEnabled(true);
        this.properties.setCircuitBreakerFailureThreshold(5);
        this.properties.setCircuitBreakerOpenDurationMs(15_000L);
        this.properties.setCircuitBreakerOpenJitterMs(3_000L);
        this.breaker = new CacheCircuitBreaker(this.properties, this.clock, () -> 2_000L);
    }

    @Test
    @DisplayName("Should transition CLOSED -> OPEN after 5 failures, reject until openDuration+jitter, then allow 1 HALF_OPEN probe")
    void stateLifecycle_ClosedToOpenToHalfOpenToClosed() {
        for (int i = 1; i <= 4; i++) {
            assertEquals(Permission.ALLOW, breaker.tryAcquirePermission());
            breaker.recordFailure(Permission.ALLOW);
            assertEquals(State.CLOSED, breaker.getState());
            assertEquals(i, breaker.getConsecutiveFailures());
        }

        // 5th failure trips OPEN for 15s + 2s jitter = 17_000ms (openUntil = 117_000)
        assertEquals(Permission.ALLOW, breaker.tryAcquirePermission());
        breaker.recordFailure(Permission.ALLOW);
        assertEquals(State.OPEN, breaker.getState());
        assertFalse(breaker.isProbeInFlight());

        // Still before openUntil -> REJECT
        clock.advanceMillis(16_999L);
        assertEquals(Permission.REJECT, breaker.tryAcquirePermission());

        // At openUntil -> single probe wins HALF_OPEN
        clock.advanceMillis(1L);
        assertEquals(Permission.ALLOW_PROBE, breaker.tryAcquirePermission());
        assertEquals(State.HALF_OPEN, breaker.getState());
        assertTrue(breaker.isProbeInFlight());

        // Concurrent caller while probe in-flight -> REJECT
        assertEquals(Permission.REJECT, breaker.tryAcquirePermission());

        // Probe succeeds -> CLOSED and consecutiveFailures reset to 0
        breaker.recordSuccess(Permission.ALLOW_PROBE);
        assertEquals(State.CLOSED, breaker.getState());
        assertEquals(0, breaker.getConsecutiveFailures());
        assertFalse(breaker.isProbeInFlight());
    }

    @Test
    @DisplayName("HALF_OPEN probe failure should immediately transition back to OPEN with fresh jittered deadline")
    void halfOpen_ProbeFailure_ReopensWithFreshDeadline() {
        tripOpen();
        clock.advanceMillis(17_000L);

        assertEquals(Permission.ALLOW_PROBE, breaker.tryAcquirePermission());
        assertEquals(State.HALF_OPEN, breaker.getState());

        breaker.recordFailure(Permission.ALLOW_PROBE);
        assertEquals(State.OPEN, breaker.getState());
        assertFalse(breaker.isProbeInFlight());

        clock.advanceMillis(16_999L);
        assertEquals(Permission.REJECT, breaker.tryAcquirePermission());
        clock.advanceMillis(1L);
        assertEquals(Permission.ALLOW_PROBE, breaker.tryAcquirePermission());
    }

    @Test
    @DisplayName("releaseProbe on non-transport error should free HALF_OPEN probe slot without changing failure count")
    void halfOpen_ReleaseProbe_FreesProbeSlotNeutrally() {
        tripOpen();
        clock.advanceMillis(17_000L);

        assertEquals(Permission.ALLOW_PROBE, breaker.tryAcquirePermission());
        int failuresBefore = breaker.getConsecutiveFailures();
        assertTrue(breaker.isProbeInFlight());

        breaker.releaseProbe(Permission.ALLOW_PROBE);
        assertEquals(State.HALF_OPEN, breaker.getState());
        assertFalse(breaker.isProbeInFlight());
        assertEquals(failuresBefore, breaker.getConsecutiveFailures());

        // Next caller can immediately take the single probe slot
        assertEquals(Permission.ALLOW_PROBE, breaker.tryAcquirePermission());
        assertTrue(breaker.isProbeInFlight());
    }

    @Test
    @DisplayName("Late ALLOW completions from before circuit opened must not clobber OPEN or HALF_OPEN state")
    void lateAllowCompletion_WhenOpenOrHalfOpen_DoesNotClobberState() {
        tripOpen();
        breaker.recordSuccess(Permission.ALLOW);
        assertEquals(State.OPEN, breaker.getState());

        clock.advanceMillis(17_000L);
        assertEquals(Permission.ALLOW_PROBE, breaker.tryAcquirePermission());
        breaker.recordSuccess(Permission.ALLOW);
        breaker.recordFailure(Permission.ALLOW);
        assertEquals(State.HALF_OPEN, breaker.getState());
        assertTrue(breaker.isProbeInFlight());
    }

    @Test
    @DisplayName("isTransportFailure should accurately distinguish transport failures from command/serialization errors")
    void isTransportFailure_ClassifiesExceptionsAccurately() {
        assertTrue(CacheCircuitBreaker.isTransportFailure(new RedisConnectionFailureException("down")));
        assertTrue(CacheCircuitBreaker.isTransportFailure(new QueryTimeoutException("timeout")));
        assertTrue(CacheCircuitBreaker.isTransportFailure(new PoolException("pool exhausted")));
        assertTrue(CacheCircuitBreaker.isTransportFailure(new RedisCommandTimeoutException("cmd timeout")));
        assertTrue(CacheCircuitBreaker.isTransportFailure(new RedisConnectionException("refused")));
        assertTrue(CacheCircuitBreaker.isTransportFailure(
                new RedisSystemException("wrapped", new RedisCommandTimeoutException("timeout"))));
        assertTrue(CacheCircuitBreaker.isTransportFailure(new RuntimeException(new IOException("reset by peer"))));
        assertTrue(CacheCircuitBreaker.isTransportFailure(new RuntimeException(new TimeoutException("timed out"))));

        assertFalse(CacheCircuitBreaker.isTransportFailure(new RedisCommandExecutionException("WRONGTYPE")));
        assertFalse(CacheCircuitBreaker.isTransportFailure(
                new RedisSystemException("wrapped", new RedisCommandExecutionException("ERR syntax"))));
        assertFalse(CacheCircuitBreaker.isTransportFailure(new JsonParseException(null, "bad json")));
        assertFalse(CacheCircuitBreaker.isTransportFailure(new IllegalArgumentException("bad arg")));
    }

    @Test
    @DisplayName("CAS Race: 20 concurrent threads racing at OPEN expiry must elect exactly 1 ALLOW_PROBE and reject 19")
    void concurrentOpenToHalfOpen_20ThreadsRace_ExactlyOneWinsProbe() throws Exception {
        tripOpen();
        clock.advanceMillis(17_000L);

        int threads = 20;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        AtomicInteger probeWinners = new AtomicInteger(0);
        AtomicInteger rejections = new AtomicInteger(0);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    Permission p = breaker.tryAcquirePermission();
                    if (p == Permission.ALLOW_PROBE) {
                        probeWinners.incrementAndGet();
                    } else if (p == Permission.REJECT) {
                        rejections.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
            assertEquals(1, probeWinners.get());
            assertEquals(threads - 1, rejections.get());
            assertEquals(State.HALF_OPEN, breaker.getState());
            assertTrue(breaker.isProbeInFlight());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("CAS Race: 20 concurrent recordFailure calls on threshold=10 must not lose updates and cleanly trip OPEN")
    void concurrentRecordFailure_AtomicCas_NoLostIncrements() throws Exception {
        properties.setCircuitBreakerFailureThreshold(10);
        CacheCircuitBreaker raceBreaker = new CacheCircuitBreaker(properties, clock, () -> 0L);

        int threads = 20;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    raceBreaker.recordFailure(Permission.ALLOW);
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
            assertEquals(State.OPEN, raceBreaker.getState());
            assertEquals(10, raceBreaker.getConsecutiveFailures());
            assertFalse(raceBreaker.isProbeInFlight());
        } finally {
            pool.shutdownNow();
        }
    }

    private void tripOpen() {
        for (int i = 0; i < 5; i++) {
            breaker.recordFailure(Permission.ALLOW);
        }
        assertEquals(State.OPEN, breaker.getState());
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong currentMillis;

        private MutableClock(final long initialMillis) {
            this.currentMillis = new AtomicLong(initialMillis);
        }

        void advanceMillis(final long deltaMillis) {
            this.currentMillis.addAndGet(deltaMillis);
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
            return Instant.ofEpochMilli(this.currentMillis.get());
        }

        @Override
        public long millis() {
            return this.currentMillis.get();
        }
    }
}
