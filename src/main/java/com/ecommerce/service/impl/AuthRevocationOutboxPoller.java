package com.ecommerce.service.impl;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.ecommerce.metrics.AuthRevocationMetrics;
import com.ecommerce.model.AuthRevocationOutbox;
import com.ecommerce.model.AuthRevocationOutboxEventType;
import com.ecommerce.model.AuthRevocationOutboxStatus;
import com.ecommerce.repository.AuthRevocationOutboxRepository;
import com.ecommerce.service.AuthRevocationOutboxService;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
public class AuthRevocationOutboxPoller {

    private static final int MAX_ERROR_LENGTH = 500;
    private static final int MAX_BATCHES_PER_SCHEDULED_TICK = 10;
    private static final EnumSet<AuthRevocationOutboxStatus> ACTIVE_STATUSES = EnumSet.of(
            AuthRevocationOutboxStatus.PENDING,
            AuthRevocationOutboxStatus.PROCESSING
    );
    private static final EnumSet<AuthRevocationOutboxStatus> TERMINAL_CLEANUP_STATUSES = EnumSet.of(
            AuthRevocationOutboxStatus.PROCESSED,
            AuthRevocationOutboxStatus.EXPIRED
    );

    public record ClaimedOutboxEvent(
            Long id,
            AuthRevocationOutboxEventType eventType,
            String targetKey,
            Long targetVersion,
            Instant expiresAt,
            int retryCount,
            String claimToken
    ) {
        static ClaimedOutboxEvent from(final AuthRevocationOutbox entity) {
            return new ClaimedOutboxEvent(
                    entity.getId(),
                    entity.getEventType(),
                    entity.getTargetKey(),
                    entity.getTargetVersion(),
                    entity.getExpiresAt(),
                    entity.getRetryCount(),
                    entity.getClaimToken()
            );
        }
    }

    private final AuthRevocationOutboxRepository outboxRepository;
    private final AuthRevocationOutboxService outboxService;
    private final AuthRevocationMetrics metrics;
    private final TransactionTemplate requiresNewTx;
    private final TransactionTemplate readOnlyTx;
    private Clock clock = Clock.systemUTC();

    @Value("${app.auth.outbox.poller.enabled:true}")
    private boolean pollerEnabled = true;

    @Value("${app.auth.outbox.batch-size:50}")
    private int batchSize = 50;

    @Value("${app.auth.outbox.lease-duration-ms:30000}")
    private long leaseDurationMs = 30_000L;

    @Value("${app.auth.outbox.max-retries:10}")
    private int maxRetries = 10;

    @Value("${app.auth.outbox.backoff-base-ms:2000}")
    private long backoffBaseMs = 2_000L;

    @Value("${app.auth.outbox.backoff-max-ms:60000}")
    private long backoffMaxMs = 60_000L;

    @Value("${app.auth.outbox.processed-retention-hours:24}")
    private long processedRetentionHours = 24L;

    @Value("${app.auth.outbox.dead-retention-days:7}")
    private long deadRetentionDays = 7L;

    public AuthRevocationOutboxPoller(
            final AuthRevocationOutboxRepository outboxRepository,
            final AuthRevocationOutboxService outboxService,
            final AuthRevocationMetrics metrics,
            final PlatformTransactionManager transactionManager) {
        this.outboxRepository = outboxRepository;
        this.outboxService = outboxService;
        this.metrics = metrics;

        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        this.readOnlyTx = new TransactionTemplate(transactionManager);
        this.readOnlyTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readOnlyTx.setReadOnly(true);
    }

    @Scheduled(fixedDelayString = "${app.auth.outbox.poll-delay-ms:2000}")
    public void scheduledPoll() {
        if (!this.pollerEnabled) {
            return;
        }
        try {
            int batches = 0;
            while (batches < MAX_BATCHES_PER_SCHEDULED_TICK) {
                int claimed = pollOnce();
                batches++;
                if (claimed < this.batchSize) {
                    break;
                }
            }
        } catch (RuntimeException ex) {
            log.error("Auth revocation outbox poll cycle failed: {}", ex.getMessage(), ex);
        }
    }

    @Scheduled(fixedDelayString = "${app.auth.outbox.cleanup-delay-ms:300000}")
    public void scheduledCleanup() {
        if (!this.pollerEnabled) {
            return;
        }
        try {
            cleanupOldEvents();
        } catch (RuntimeException ex) {
            log.error("Auth revocation outbox retention cleanup failed: {}", ex.getMessage(), ex);
        }
    }

    /**
     * Claims up to batchSize due/expired-lease outbox rows in a short DB transaction (FOR UPDATE SKIP LOCKED),
     * commits the claim transaction, and dispatches each event to Auth Redis outside any DB transaction.
     */
    public int pollOnce() {
        List<ClaimedOutboxEvent> claimed = claimBatch();
        for (ClaimedOutboxEvent event : claimed) {
            processClaimedEvent(event);
        }
        refreshOutboxGaugesSafe();
        return claimed.size();
    }

    /**
     * Actively drains unexpired PENDING outbox rows (including those in retry backoff) and expired-lease
     * PROCESSING rows during projection recovery catch-up without holding any DB transaction during Redis calls.
     */
    public int drainForRecovery() {
        int totalDrained = 0;
        for (int batch = 0; batch < MAX_BATCHES_PER_SCHEDULED_TICK; batch++) {
            List<ClaimedOutboxEvent> claimed = claimRecoveryDrainBatch();
            if (claimed.isEmpty()) {
                break;
            }
            for (ClaimedOutboxEvent event : claimed) {
                processClaimedEvent(event);
            }
            totalDrained += claimed.size();
            if (claimed.size() < this.batchSize) {
                break;
            }
        }
        refreshOutboxGaugesSafe();
        return totalDrained;
    }

    /**
     * Claims a batch of eligible events in an isolated REQUIRES_NEW DB transaction without any Redis I/O.
     */
    public List<ClaimedOutboxEvent> claimBatch() {
        return claimBatchInternal(false);
    }

    private List<ClaimedOutboxEvent> claimRecoveryDrainBatch() {
        return claimBatchInternal(true);
    }

    private List<ClaimedOutboxEvent> claimBatchInternal(final boolean recoveryDrain) {
        final String claimToken = UUID.randomUUID().toString();
        final Instant now = Instant.now(this.clock);
        final Instant leaseUntil = now.plusMillis(this.leaseDurationMs);

        List<ClaimedOutboxEvent> result = this.requiresNewTx.execute(status -> {
            List<AuthRevocationOutbox> rows = recoveryDrain
                    ? this.outboxRepository.findRecoveryDrainBatchForUpdate(now, this.batchSize)
                    : this.outboxRepository.findClaimableBatchForUpdate(now, this.batchSize);
            if (rows.isEmpty()) {
                return List.of();
            }
            List<ClaimedOutboxEvent> snapshots = new ArrayList<>(rows.size());
            for (AuthRevocationOutbox row : rows) {
                row.claim(claimToken, leaseUntil);
                snapshots.add(ClaimedOutboxEvent.from(row));
            }
            this.outboxRepository.saveAllAndFlush(rows);
            return snapshots;
        });
        return result != null ? result : List.of();
    }

    /**
     * Processes a previously claimed outbox snapshot outside any DB transaction, then completes its DB state
     * using claim-token fencing in an isolated short REQUIRES_NEW transaction.
     */
    public void processClaimedEvent(final ClaimedOutboxEvent event) {
        Instant now = Instant.now(this.clock);
        long remainingTtlMs = Duration.between(now, event.expiresAt()).toMillis();

        if (remainingTtlMs <= 0) {
            completeAsExpired(event, now);
            return;
        }

        try {
            this.outboxService.dispatchToRedis(
                    event.eventType(),
                    event.targetKey(),
                    event.targetVersion(),
                    remainingTtlMs
            );
        } catch (RuntimeException ex) {
            handleDeliveryFailure(event, ex);
            return;
        }

        completeAsProcessed(event, Instant.now(this.clock));
    }

    /**
     * Cleans up aged terminal rows (PROCESSED / EXPIRED) and expired aged DEAD rows.
     * NEVER deletes unexpired DEAD rows (expiresAt > now) or PENDING/PROCESSING rows.
     */
    public int cleanupOldEvents() {
        Instant now = Instant.now(this.clock);
        Instant terminalCutoff = now.minus(this.processedRetentionHours, ChronoUnit.HOURS);
        Instant deadCutoff = now.minus(this.deadRetentionDays, ChronoUnit.DAYS);

        Integer deleted = this.requiresNewTx.execute(status -> {
            int terminalDeleted = this.outboxRepository.deleteTerminalOlderThan(TERMINAL_CLEANUP_STATUSES, terminalCutoff);
            int expiredDeadDeleted = this.outboxRepository.deleteExpiredDeadOlderThan(
                    AuthRevocationOutboxStatus.DEAD,
                    now,
                    deadCutoff
            );
            return terminalDeleted + expiredDeadDeleted;
        });

        int total = deleted != null ? deleted : 0;
        if (total > 0) {
            log.info("Auth revocation outbox retention cleanup deleted {} aged terminal/expired-dead row(s)", total);
        }
        return total;
    }

    public long computeEqualJitterBackoffMs(final int retryCount) {
        int shift = Math.min(Math.max(0, retryCount - 1), 30);
        long multiplier = 1L << shift;
        long rawBase;
        if (this.backoffBaseMs > 0 && multiplier > Long.MAX_VALUE / this.backoffBaseMs) {
            rawBase = this.backoffMaxMs;
        } else {
            rawBase = this.backoffBaseMs * multiplier;
        }
        long cappedBase = Math.min(Math.max(1L, rawBase), Math.max(1L, this.backoffMaxMs));
        long half = cappedBase / 2L;
        long jitterBound = Math.max(1L, cappedBase - half + 1L);
        return half + ThreadLocalRandom.current().nextLong(jitterBound);
    }

    void setClock(final Clock clock) {
        this.clock = clock;
    }

    private void completeAsProcessed(final ClaimedOutboxEvent event, final Instant processedAt) {
        Integer updated = this.requiresNewTx.execute(status -> this.outboxRepository.markProcessedIfClaimed(
                event.id(),
                AuthRevocationOutboxStatus.PROCESSING,
                event.claimToken(),
                AuthRevocationOutboxStatus.PROCESSED,
                processedAt
        ));
        if (updated != null && updated == 1) {
            this.metrics.recordProcessed("poller");
            log.debug("Auth outbox event id={} ({} target={}) marked PROCESSED by poller",
                    event.id(), event.eventType(), event.targetKey());
        } else {
            this.metrics.recordStaleClaim();
            log.warn("Stale claim rejected while marking outbox event id={} PROCESSED (claimToken superseded)",
                    event.id());
        }
    }

    private void completeAsExpired(final ClaimedOutboxEvent event, final Instant now) {
        Integer updated = this.requiresNewTx.execute(status -> this.outboxRepository.markExpiredIfClaimed(
                event.id(),
                AuthRevocationOutboxStatus.PROCESSING,
                event.claimToken(),
                AuthRevocationOutboxStatus.EXPIRED,
                now
        ));
        if (updated != null && updated == 1) {
            this.metrics.recordExpired();
            log.info("Auth outbox event id={} ({} target={}) marked EXPIRED (all affected JWTs expired at {})",
                    event.id(), event.eventType(), event.targetKey(), event.expiresAt());
        } else {
            this.metrics.recordStaleClaim();
            log.warn("Stale or premature claim rejected while marking outbox event id={} EXPIRED", event.id());
        }
    }

    private void handleDeliveryFailure(final ClaimedOutboxEvent event, final RuntimeException ex) {
        Instant now = Instant.now(this.clock);
        if (!now.isBefore(event.expiresAt())) {
            completeAsExpired(event, now);
            return;
        }

        int nextRetryCount = event.retryCount() + 1;
        String errorMessage = truncateError(ex);

        if (nextRetryCount >= this.maxRetries) {
            Integer updated = this.requiresNewTx.execute(status -> this.outboxRepository.markDeadIfClaimed(
                    event.id(),
                    AuthRevocationOutboxStatus.PROCESSING,
                    event.claimToken(),
                    AuthRevocationOutboxStatus.DEAD,
                    nextRetryCount,
                    errorMessage
            ));
            if (updated != null && updated == 1) {
                this.metrics.recordDead();
                log.error("Auth outbox event id={} ({} target={}) moved to DEAD DLQ after {} retries "
                                + "(revocation NOT confirmed on Auth Redis; expiresAt={}): {}",
                        event.id(), event.eventType(), event.targetKey(), nextRetryCount, event.expiresAt(), errorMessage);
            } else {
                this.metrics.recordStaleClaim();
                log.warn("Stale claim rejected while moving outbox event id={} to DEAD DLQ", event.id());
            }
            return;
        }

        long backoffMs = computeEqualJitterBackoffMs(nextRetryCount);
        Instant nextRetryAt = now.plusMillis(backoffMs);
        Integer updated = this.requiresNewTx.execute(status -> this.outboxRepository.rescheduleIfClaimed(
                event.id(),
                AuthRevocationOutboxStatus.PROCESSING,
                event.claimToken(),
                AuthRevocationOutboxStatus.PENDING,
                nextRetryCount,
                nextRetryAt,
                errorMessage
        ));
        if (updated != null && updated == 1) {
            this.metrics.recordRetry();
            log.warn("Auth outbox event id={} ({} target={}) delivery failed (retry {}/{}); rescheduled in {} ms: {}",
                    event.id(), event.eventType(), event.targetKey(), nextRetryCount, this.maxRetries, backoffMs, errorMessage);
        } else {
            this.metrics.recordStaleClaim();
            log.warn("Stale claim rejected while rescheduling outbox event id={}", event.id());
        }
    }

    private void refreshOutboxGaugesSafe() {
        try {
            Instant now = Instant.now(this.clock);
            this.readOnlyTx.executeWithoutResult(status -> {
                long pending = this.outboxRepository.countByStatusIn(ACTIVE_STATUSES);
                long dead = this.outboxRepository.countByStatusAndExpiresAtAfter(AuthRevocationOutboxStatus.DEAD, now);
                long oldestAgeSeconds = this.outboxRepository.findOldestCreatedAtByStatusIn(ACTIVE_STATUSES)
                        .map(oldest -> Math.max(0L, Duration.between(oldest, now).getSeconds()))
                        .orElse(0L);
                this.metrics.updateOutboxGauges(pending, dead, oldestAgeSeconds);
            });
        } catch (RuntimeException ex) {
            log.debug("Failed to refresh auth outbox Micrometer gauges: {}", ex.getMessage());
        }
    }

    private String truncateError(final Throwable ex) {
        String raw = ex.getClass().getSimpleName() + ": " + (ex.getMessage() != null ? ex.getMessage() : "no message");
        if (raw.length() <= MAX_ERROR_LENGTH) {
            return raw;
        }
        return raw.substring(0, MAX_ERROR_LENGTH);
    }
}
