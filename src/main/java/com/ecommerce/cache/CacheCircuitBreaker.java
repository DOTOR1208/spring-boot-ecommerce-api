package com.ecommerce.cache;

import java.io.IOException;
import java.time.Clock;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.PoolException;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;

import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisCommandTimeoutException;
import io.lettuce.core.RedisConnectionException;
import lombok.extern.slf4j.Slf4j;

/**
 * Shared in-JVM fail-open circuit breaker guarding transport calls to {@code ecommerce-redis-cache}
 * (both Product Cache operations and, in PR #40, the Public Product Rate Limiter).
 *
 * <p>Thread-safety &amp; invariants:
 * <ul>
 *     <li>All state transitions use atomic CAS loops ({@code compareAndSet}/{@code updateAndGet})
 *         on an immutable {@link Snapshot} so concurrent threads never lose failure increments.</li>
 *     <li>Only genuine Redis transport/connectivity/timeout failures count toward opening the circuit
 *         (see {@link #isTransportFailure(Throwable)}). Serialization errors, payload corruption,
 *         command execution errors, and HTTP 429 decisions do not trip the breaker.</li>
 *     <li>In {@code HALF_OPEN}, at most one single probe ({@link Permission#ALLOW_PROBE}) is permitted
 *         at a time across all callers. Non-transport failures on a probe must call
 *         {@link #releaseProbe(Permission)} so {@code probeInFlight} never leaks.</li>
 * </ul>
 */
@Slf4j
@Component
public class CacheCircuitBreaker {

    private static final int MAX_CAUSE_DEPTH = 10;

    public enum State {
        CLOSED(0),
        OPEN(1),
        HALF_OPEN(2);

        private final int code;

        State(final int code) {
            this.code = code;
        }

        public int getCode() {
            return this.code;
        }
    }

    public enum Permission {
        ALLOW,
        ALLOW_PROBE,
        REJECT
    }

    record Snapshot(State state, int consecutiveFailures, long openUntilMillis, boolean probeInFlight) {
        static Snapshot closed() {
            return new Snapshot(State.CLOSED, 0, 0L, false);
        }
    }

    private final ProductCacheProperties properties;
    private final Clock clock;
    private final LongSupplier openJitterSupplier;
    private final AtomicReference<Snapshot> stateRef = new AtomicReference<>(Snapshot.closed());

    @Autowired
    public CacheCircuitBreaker(final ProductCacheProperties properties) {
        this(
                properties,
                Clock.systemUTC(),
                () -> {
                    long maxJitter = Math.max(0L, properties.getCircuitBreakerOpenJitterMs());
                    return maxJitter == 0L ? 0L : ThreadLocalRandom.current().nextLong(0L, maxJitter + 1L);
                }
        );
    }

    public CacheCircuitBreaker(
            final ProductCacheProperties properties,
            final Clock clock,
            final LongSupplier openJitterSupplier) {
        this.properties = properties;
        this.clock = clock;
        this.openJitterSupplier = openJitterSupplier;
    }

    public Permission tryAcquirePermission() {
        if (!this.properties.isCircuitBreakerEnabled()) {
            return Permission.ALLOW;
        }
        while (true) {
            Snapshot current = this.stateRef.get();
            if (current.state() == State.CLOSED) {
                return Permission.ALLOW;
            }
            if (current.state() == State.HALF_OPEN) {
                if (current.probeInFlight()) {
                    return Permission.REJECT;
                }
                Snapshot probing = new Snapshot(
                        State.HALF_OPEN,
                        current.consecutiveFailures(),
                        current.openUntilMillis(),
                        true
                );
                if (this.stateRef.compareAndSet(current, probing)) {
                    return Permission.ALLOW_PROBE;
                }
                continue;
            }

            // State == OPEN
            long now = this.clock.millis();
            if (now < current.openUntilMillis()) {
                return Permission.REJECT;
            }
            Snapshot halfOpen = new Snapshot(
                    State.HALF_OPEN,
                    current.consecutiveFailures(),
                    current.openUntilMillis(),
                    true
            );
            if (this.stateRef.compareAndSet(current, halfOpen)) {
                log.info("Cache Redis circuit breaker transitioning OPEN -> HALF_OPEN (single probe permitted)");
                return Permission.ALLOW_PROBE;
            }
        }
    }

    public void recordSuccess(final Permission permission) {
        if (permission == null || permission == Permission.REJECT || !this.properties.isCircuitBreakerEnabled()) {
            return;
        }
        boolean closedFromHalfOpen = false;
        while (true) {
            Snapshot current = this.stateRef.get();
            if (permission == Permission.ALLOW_PROBE && current.state() == State.HALF_OPEN) {
                if (this.stateRef.compareAndSet(current, Snapshot.closed())) {
                    closedFromHalfOpen = true;
                    break;
                }
                continue;
            }
            if (current.state() == State.CLOSED) {
                if (current.consecutiveFailures() == 0) {
                    break;
                }
                if (this.stateRef.compareAndSet(current, Snapshot.closed())) {
                    break;
                }
                continue;
            }
            // Ignore late ALLOW completions from before the breaker opened
            break;
        }
        if (closedFromHalfOpen) {
            log.info("Cache Redis circuit breaker probe succeeded: HALF_OPEN -> CLOSED");
        }
    }

    public void recordFailure(final Permission permission) {
        if (permission == null || permission == Permission.REJECT || !this.properties.isCircuitBreakerEnabled()) {
            return;
        }
        int threshold = Math.max(1, this.properties.getCircuitBreakerFailureThreshold());
        long openDurationMs = Math.max(1000L, this.properties.getCircuitBreakerOpenDurationMs());

        boolean openedNow = false;
        boolean reopenedFromHalfOpen = false;
        long targetOpenUntil = 0L;
        int recordedFailures = 0;

        while (true) {
            Snapshot current = this.stateRef.get();
            long now = this.clock.millis();
            long jitter = Math.max(0L, this.openJitterSupplier.getAsLong());

            if (permission == Permission.ALLOW_PROBE && current.state() == State.HALF_OPEN) {
                long openUntil = now + openDurationMs + jitter;
                Snapshot reopened = new Snapshot(State.OPEN, current.consecutiveFailures() + 1, openUntil, false);
                if (this.stateRef.compareAndSet(current, reopened)) {
                    reopenedFromHalfOpen = true;
                    targetOpenUntil = openUntil;
                    break;
                }
                continue;
            }

            if (current.state() == State.CLOSED) {
                int nextFailures = current.consecutiveFailures() + 1;
                if (nextFailures >= threshold) {
                    long openUntil = now + openDurationMs + jitter;
                    Snapshot opened = new Snapshot(State.OPEN, nextFailures, openUntil, false);
                    if (this.stateRef.compareAndSet(current, opened)) {
                        openedNow = true;
                        targetOpenUntil = openUntil;
                        recordedFailures = nextFailures;
                        break;
                    }
                } else {
                    Snapshot incremented = new Snapshot(State.CLOSED, nextFailures, 0L, false);
                    if (this.stateRef.compareAndSet(current, incremented)) {
                        break;
                    }
                }
                continue;
            }

            // Already OPEN or HALF_OPEN owned by another probe; do not clobber active state
            break;
        }

        if (reopenedFromHalfOpen) {
            log.warn("Cache Redis circuit breaker probe failed: HALF_OPEN -> OPEN (openUntilMs={})", targetOpenUntil);
        } else if (openedNow) {
            log.warn("Cache Redis circuit breaker tripped CLOSED -> OPEN after {} consecutive transport failures (openUntilMs={})",
                    recordedFailures, targetOpenUntil);
        }
    }

    /**
     * Releases an in-flight {@code HALF_OPEN} probe slot without altering failure counts or
     * closing/reopening the breaker (used when a probe fails due to a non-transport error).
     */
    public void releaseProbe(final Permission permission) {
        if (permission != Permission.ALLOW_PROBE) {
            return;
        }
        this.stateRef.updateAndGet(current -> {
            if (current.state() == State.HALF_OPEN && current.probeInFlight()) {
                return new Snapshot(State.HALF_OPEN, current.consecutiveFailures(), current.openUntilMillis(), false);
            }
            return current;
        });
    }

    public State getState() {
        return this.stateRef.get().state();
    }

    public int getConsecutiveFailures() {
        return this.stateRef.get().consecutiveFailures();
    }

    public boolean isProbeInFlight() {
        return this.stateRef.get().probeInFlight();
    }

    public void reset() {
        this.stateRef.set(Snapshot.closed());
    }

    /**
     * Classifies whether a Throwable represents a Redis transport/connectivity/timeout failure.
     * Command syntax/type errors ({@link RedisCommandExecutionException}), serialization errors,
     * and application errors return {@code false}.
     */
    public static boolean isTransportFailure(final Throwable throwable) {
        Throwable current = throwable;
        int depth = 0;
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            // Note: Jackson JsonProcessingException extends IOException, so exclude it explicitly
            if (current instanceof RedisCommandExecutionException
                    || current instanceof JsonProcessingException) {
                return false;
            }
            if (current instanceof RedisConnectionFailureException
                    || current instanceof QueryTimeoutException
                    || current instanceof PoolException
                    || current instanceof RedisCommandTimeoutException
                    || current instanceof RedisConnectionException
                    || current instanceof IOException
                    || current instanceof TimeoutException) {
                return true;
            }
            current = current.getCause();
            depth++;
        }
        return false;
    }
}
