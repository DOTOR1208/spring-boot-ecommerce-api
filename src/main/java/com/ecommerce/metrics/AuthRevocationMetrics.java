package com.ecommerce.metrics;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.stereotype.Component;

import com.ecommerce.model.AuthProjectionStateStatus;
import com.ecommerce.model.AuthRevocationOutboxEventType;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

@Component
public class AuthRevocationMetrics {

    private final MeterRegistry meterRegistry;

    private final AtomicLong pendingCount = new AtomicLong(0L);
    private final AtomicLong deadCount = new AtomicLong(0L);
    private final AtomicLong oldestPendingAgeSeconds = new AtomicLong(0L);
    private final AtomicLong projectionStateCode = new AtomicLong(AuthProjectionStateStatus.UNINITIALIZED.getCode());
    private final AtomicLong projectionEpoch = new AtomicLong(0L);

    private final Counter fastPathSuccessCounter;
    private final Counter fastPathFailureCounter;
    private final Counter retryCounter;
    private final Counter deadCounter;
    private final Counter expiredCounter;
    private final Counter staleClaimCounter;
    private final Counter recoveryFailureCounter;
    private final Counter driftDetectedCounter;

    public AuthRevocationMetrics(final MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;

        Gauge.builder("auth.outbox.pending.count", this.pendingCount, AtomicLong::get)
                .description("Current count of PENDING and PROCESSING auth revocation outbox events")
                .register(meterRegistry);

        Gauge.builder("auth.outbox.dead.count", this.deadCount, AtomicLong::get)
                .description("Current count of unexpired DEAD auth revocation outbox events")
                .register(meterRegistry);

        Gauge.builder("auth.outbox.oldest.pending.age.seconds", this.oldestPendingAgeSeconds, AtomicLong::get)
                .description("Age in seconds of the oldest PENDING or PROCESSING auth revocation outbox event")
                .register(meterRegistry);

        this.fastPathSuccessCounter = Counter.builder("auth.outbox.fastpath.success.total")
                .description("Total auth revocation outbox events synced immediately on afterCommit fast path")
                .register(meterRegistry);

        this.fastPathFailureCounter = Counter.builder("auth.outbox.fastpath.failure.total")
                .description("Total auth revocation outbox fast path attempts that fell back to poller")
                .register(meterRegistry);

        this.retryCounter = Counter.builder("auth.outbox.retry.total")
                .description("Total auth revocation outbox retry schedules")
                .register(meterRegistry);

        this.deadCounter = Counter.builder("auth.outbox.dead.total")
                .description("Total auth revocation outbox events moved to DEAD DLQ")
                .register(meterRegistry);

        this.expiredCounter = Counter.builder("auth.outbox.expired.total")
                .description("Total auth revocation outbox events marked EXPIRED after JWT expiration window")
                .register(meterRegistry);

        this.staleClaimCounter = Counter.builder("auth.outbox.stale_claim.total")
                .description("Total fenced outbox completion attempts rejected due to stale claim token")
                .register(meterRegistry);

        Gauge.builder("auth.projection.state", this.projectionStateCode, AtomicLong::get)
                .description("Current Auth Redis projection readiness state code (0=UNINITIALIZED..4=DEGRADED)")
                .register(meterRegistry);

        Gauge.builder("auth.projection.epoch", this.projectionEpoch, AtomicLong::get)
                .description("Current monotonic Auth Redis projection recovery epoch")
                .register(meterRegistry);

        this.recoveryFailureCounter = Counter.builder("auth.projection.recovery.failure.total")
                .description("Total Auth Redis projection recovery failures or aborted attempts")
                .register(meterRegistry);

        this.driftDetectedCounter = Counter.builder("auth.projection.drift.detected.total")
                .description("Total unknown-scope Auth Redis projection drift events detected by audit")
                .register(meterRegistry);
    }

    public void recordEnqueued(final AuthRevocationOutboxEventType eventType) {
        Counter.builder("auth.outbox.enqueued.total")
                .tag("event_type", eventType.name())
                .register(this.meterRegistry)
                .increment();
    }

    public void recordFastPathSuccess() {
        this.fastPathSuccessCounter.increment();
    }

    public void recordFastPathFailure() {
        this.fastPathFailureCounter.increment();
    }

    public void recordProcessed(final String path) {
        Counter.builder("auth.outbox.processed.total")
                .tag("path", path)
                .register(this.meterRegistry)
                .increment();
    }

    public void recordRetry() {
        this.retryCounter.increment();
    }

    public void recordDead() {
        this.deadCounter.increment();
    }

    public void recordExpired() {
        this.expiredCounter.increment();
    }

    public void recordStaleClaim() {
        this.staleClaimCounter.increment();
    }

    public void recordRedisWriteDuration(final String operation, final long durationNanos) {
        Timer.builder("auth.redis.write.duration")
                .tag("operation", operation)
                .register(this.meterRegistry)
                .record(durationNanos, TimeUnit.NANOSECONDS);
    }

    public void recordRedisError(final String operation) {
        Counter.builder("auth.redis.error.total")
                .tag("operation", operation)
                .register(this.meterRegistry)
                .increment();
    }

    public void updateOutboxGauges(final long pending, final long dead, final long oldestAgeSeconds) {
        this.pendingCount.set(Math.max(0L, pending));
        this.deadCount.set(Math.max(0L, dead));
        this.oldestPendingAgeSeconds.set(Math.max(0L, oldestAgeSeconds));
    }

    public void updateProjectionState(final AuthProjectionStateStatus status, final long epoch) {
        if (status != null) {
            this.projectionStateCode.set(status.getCode());
        }
        this.projectionEpoch.set(Math.max(0L, epoch));
    }

    public void recordRecoveryFailure() {
        this.recoveryFailureCounter.increment();
    }

    public void recordDriftDetected() {
        this.driftDetectedCounter.increment();
    }
}
