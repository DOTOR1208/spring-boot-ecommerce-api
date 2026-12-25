package com.ecommerce.service.impl;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.ecommerce.metrics.AuthRevocationMetrics;
import com.ecommerce.model.AuthProjectionState;
import com.ecommerce.model.AuthProjectionStateStatus;
import com.ecommerce.model.AuthRevocationOutboxEventType;
import com.ecommerce.model.AuthRevocationOutboxStatus;
import com.ecommerce.model.TokenFamily;
import com.ecommerce.model.User;
import com.ecommerce.repository.AuthProjectionStateRepository;
import com.ecommerce.repository.AuthRevocationOutboxRepository;
import com.ecommerce.repository.TokenFamilyRepository;
import com.ecommerce.repository.UserRepository;
import com.ecommerce.service.AuthProjectionRecoveryService;
import com.ecommerce.service.TokenBlacklistService;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class AuthProjectionRecoveryServiceImpl implements AuthProjectionRecoveryService {

    private static final EnumSet<AuthRevocationOutboxStatus> ACTIVE_OUTBOX_STATUSES = EnumSet.of(
            AuthRevocationOutboxStatus.PENDING,
            AuthRevocationOutboxStatus.PROCESSING
    );

    private enum BarrierDecision {
        PROCEED_READY,
        PROCEED_DEGRADED,
        RETRY_DRAIN,
        ABORT
    }

    private record BarrierOutcome(BarrierDecision decision, AuthProjectionStateStatus targetState) {
    }

    private final AuthProjectionStateRepository projectionStateRepository;
    private final TokenFamilyRepository tokenFamilyRepository;
    private final UserRepository userRepository;
    private final AuthRevocationOutboxRepository outboxRepository;
    private final AuthRevocationOutboxPoller outboxPoller;
    private final TokenBlacklistService tokenBlacklistService;
    private final AuthRevocationMetrics metrics;
    private final TransactionTemplate requiresNewTx;
    private final TransactionTemplate readOnlyTx;
    private final String coordinatorId;
    private final ReentrantLock recoveryLock = new ReentrantLock();
    private final AtomicBoolean asyncRecoveryQueued = new AtomicBoolean(false);
    private final ExecutorService asyncExecutor;

    @Value("${app.auth.projection.startup-recovery.enabled:true}")
    private boolean startupRecoveryEnabled = true;

    @Value("${app.auth.projection.lease-duration-ms:30000}")
    private long leaseDurationMs = 30_000L;

    @Value("${app.auth.projection.snapshot-batch-size:500}")
    private int snapshotBatchSize = 500;

    @Value("${app.auth.projection.degraded-dead-threshold:50}")
    private int degradedDeadThreshold = 50;

    @Value("${app.auth.projection.max-barrier-retries:5}")
    private int maxBarrierRetries = 5;

    @Value("${app.auth.projection.barrier-retry-delay-ms:100}")
    private long barrierRetryDelayMs = 100L;

    public AuthProjectionRecoveryServiceImpl(
            final AuthProjectionStateRepository projectionStateRepository,
            final TokenFamilyRepository tokenFamilyRepository,
            final UserRepository userRepository,
            final AuthRevocationOutboxRepository outboxRepository,
            final AuthRevocationOutboxPoller outboxPoller,
            final TokenBlacklistService tokenBlacklistService,
            final AuthRevocationMetrics metrics,
            final PlatformTransactionManager transactionManager) {
        this.projectionStateRepository = projectionStateRepository;
        this.tokenFamilyRepository = tokenFamilyRepository;
        this.userRepository = userRepository;
        this.outboxRepository = outboxRepository;
        this.outboxPoller = outboxPoller;
        this.tokenBlacklistService = tokenBlacklistService;
        this.metrics = metrics;

        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        this.readOnlyTx = new TransactionTemplate(transactionManager);
        this.readOnlyTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readOnlyTx.setReadOnly(true);

        this.coordinatorId = "coord-" + UUID.randomUUID().toString().substring(0, 8);
        this.asyncExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "auth-projection-recovery");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    void shutdownExecutor() {
        this.asyncExecutor.shutdownNow();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        try {
            ensureSingletonExists();
        } catch (RuntimeException ex) {
            log.warn("Could not seed auth_projection_state singleton on startup: {}", ex.getMessage());
            return;
        }

        if (!this.startupRecoveryEnabled) {
            return;
        }

        try {
            Optional<String> state = this.tokenBlacklistService.getProjectionState();
            Optional<Long> epoch = this.tokenBlacklistService.getProjectionEpoch();
            boolean redisReady = state.isPresent()
                    && (AuthProjectionStateStatus.READY.name().equals(state.get())
                            || AuthProjectionStateStatus.DEGRADED.name().equals(state.get()))
                    && epoch.isPresent();
            if (!redisReady) {
                log.info("Auth Redis projection is not ready on startup (state={}, epoch={}); starting recovery",
                        state.orElse("nil"), epoch.map(String::valueOf).orElse("nil"));
                runRecovery();
            } else {
                this.metrics.updateProjectionState(AuthProjectionStateStatus.valueOf(state.get()), epoch.get());
            }
        } catch (RuntimeException ex) {
            this.metrics.recordRecoveryFailure();
            log.error("Startup Auth Redis projection recovery failed (auth will remain fail-closed 503): {}",
                    ex.getMessage());
        }
    }

    @Override
    public void ensureSingletonExists() {
        try {
            this.requiresNewTx.executeWithoutResult(status -> {
                if (!this.projectionStateRepository.existsById(AuthProjectionState.SINGLETON_ID)) {
                    Instant now = findDbNow();
                    this.projectionStateRepository.saveAndFlush(AuthProjectionState.initialSingleton(now));
                }
            });
        } catch (DataIntegrityViolationException ex) {
            // Concurrent instance already inserted singleton id=1
            log.debug("Singleton auth_projection_state already seeded concurrently");
        }
    }

    @Override
    public void triggerRecoveryAsync() {
        if (!this.asyncRecoveryQueued.compareAndSet(false, true)) {
            return;
        }
        this.asyncExecutor.submit(() -> {
            this.recoveryLock.lock();
            try {
                executeRecoveryInternal(null, null);
            } catch (RuntimeException ex) {
                this.metrics.recordRecoveryFailure();
                log.error("Asynchronous Auth Redis projection recovery failed: {}", ex.getMessage());
            } finally {
                this.asyncRecoveryQueued.set(false);
                this.recoveryLock.unlock();
            }
        });
    }

    @Override
    public AuthProjectionStateStatus runRecovery() {
        return runRecoveryWithHooks(null, null);
    }

    /**
     * Package/public entry point supporting deterministic integration test hooks between recovery phases
     * without introducing production complexity or sleeps.
     */
    public AuthProjectionStateStatus runRecoveryWithHooks(
            final Runnable afterSnapshotBeforeBarrier,
            final Runnable afterBarrierBeforePublish) {
        this.recoveryLock.lock();
        try {
            return executeRecoveryInternal(afterSnapshotBeforeBarrier, afterBarrierBeforePublish);
        } catch (RuntimeException ex) {
            this.metrics.recordRecoveryFailure();
            log.error("Auth Redis projection recovery failed (DB lease preserved until expiry): {}", ex.getMessage());
            return readCurrentDbState();
        } finally {
            this.recoveryLock.unlock();
        }
    }

    @Override
    public AuthProjectionStateStatus reconcileDeadAndRecover() {
        ensureSingletonExists();
        Integer requeued = this.requiresNewTx.execute(status -> {
            Instant dbNow = findDbNow();
            return this.outboxRepository.requeueUnexpiredDeadEvents(
                    AuthRevocationOutboxStatus.DEAD,
                    AuthRevocationOutboxStatus.PENDING,
                    dbNow
            );
        });
        log.info("Admin reconcile requeued {} unexpired DEAD outbox event(s) to PENDING; starting recovery",
                requeued != null ? requeued : 0);
        return runRecovery();
    }

    private AuthProjectionStateStatus executeRecoveryInternal(
            final Runnable afterSnapshotBeforeBarrier,
            final Runnable afterBarrierBeforePublish) {
        ensureSingletonExists();

        // Phase 1: Election in MySQL (short TX #1, < 2ms, 0 Redis calls)
        Optional<Long> electedEpochOpt = electCoordinator();
        if (electedEpochOpt.isEmpty()) {
            log.info("Recovery skipped: another coordinator currently holds an active lease");
            return readCurrentDbState();
        }
        long epoch = electedEpochOpt.get();

        // Phase 2: Fence Auth Redis (outside DB TX)
        if (!this.tokenBlacklistService.startProjectionRecovery(epoch)) {
            this.metrics.recordRecoveryFailure();
            log.warn("Redis START_RECOVERY_LUA rejected epoch={} (superseded by higher epoch); aborting", epoch);
            return readCurrentDbState();
        }

        // Phase 3: Bounded Keyset Snapshot Rebuild from MySQL (outside DB TX for Redis writes)
        if (!rebuildSnapshot(epoch)) {
            this.metrics.recordRecoveryFailure();
            log.warn("Snapshot rebuild aborted at epoch={} due to lost ownership", epoch);
            return readCurrentDbState();
        }

        if (afterSnapshotBeforeBarrier != null) {
            afterSnapshotBeforeBarrier.run();
        }

        // Phase 4: Catch-up Outbox + X-lock Barrier (REBUILDING -> CUTTING_OVER) + Redis Publish + Finalize DB
        for (int attempt = 1; attempt <= this.maxBarrierRetries; attempt++) {
            // 4a. Actively drain unexpired PENDING & expired-lease PROCESSING outbox rows (outside DB TX)
            this.outboxPoller.drainForRecovery();

            // 4b. Pure-DB Barrier TX (< 2ms, X-lock waits for all in-flight S-lock revocations, 0 Redis calls)
            BarrierOutcome outcome = executeBarrierCutoverTx(epoch);
            if (outcome.decision() == BarrierDecision.RETRY_DRAIN) {
                log.debug("Barrier TX at epoch={} saw remaining active outbox events (attempt {}/{}); draining again",
                        epoch, attempt, this.maxBarrierRetries);
                sleepQuietly(this.barrierRetryDelayMs);
                continue;
            }
            if (outcome.decision() == BarrierDecision.ABORT) {
                this.metrics.recordRecoveryFailure();
                return readCurrentDbState();
            }

            AuthProjectionStateStatus targetState = outcome.targetState();
            if (afterBarrierBeforePublish != null) {
                afterBarrierBeforePublish.run();
            }

            // 4c. Publish READY/DEGRADED to Auth Redis (outside DB TX, fenced by epoch)
            if (!this.tokenBlacklistService.publishProjectionState(epoch, targetState)) {
                this.metrics.recordRecoveryFailure();
                log.warn("Redis PUBLISH_STATE_LUA rejected epoch={} for target={}; superseded by newer epoch",
                        epoch, targetState);
                return readCurrentDbState();
            }

            // 4d. Finalize DB state CUTTING_OVER -> READY/DEGRADED (short DB TX)
            boolean finalized = finalizeCutover(epoch, targetState);
            if (finalized) {
                this.metrics.updateProjectionState(targetState, epoch);
                log.info("Auth Redis projection recovery completed cleanly: state={}, epoch={}", targetState, epoch);
                return targetState;
            }
            this.metrics.recordRecoveryFailure();
            log.warn("DB finalizeCutover affected 0 rows for epoch={} (coordinator={})", epoch, this.coordinatorId);
            return readCurrentDbState();
        }

        this.metrics.recordRecoveryFailure();
        log.warn("Auth Redis projection recovery exhausted {} barrier attempts at epoch={}; staying REBUILDING",
                this.maxBarrierRetries, epoch);
        return AuthProjectionStateStatus.REBUILDING;
    }

    Optional<Long> electCoordinator() {
        return this.requiresNewTx.execute(status -> {
            Instant dbNow = findDbNow();
            AuthProjectionState state = this.projectionStateRepository.findSingletonForUpdate()
                    .orElseGet(() -> this.projectionStateRepository.saveAndFlush(
                            AuthProjectionState.initialSingleton(dbNow)));

            boolean leaseExpired = state.getLeaseUntil() == null || !state.getLeaseUntil().isAfter(dbNow);
            boolean eligible = state.getState() == AuthProjectionStateStatus.UNINITIALIZED
                    || state.getState() == AuthProjectionStateStatus.READY
                    || state.getState() == AuthProjectionStateStatus.DEGRADED
                    || leaseExpired;

            if (!eligible) {
                return Optional.empty();
            }

            long nextEpoch = state.getEpoch() + 1L;
            state.setEpoch(nextEpoch);
            state.setState(AuthProjectionStateStatus.REBUILDING);
            state.setPendingTargetState(null);
            state.setCoordinatorId(this.coordinatorId);
            state.setLeaseUntil(dbNow.plusMillis(this.leaseDurationMs));
            state.setUpdatedAt(dbNow);
            this.projectionStateRepository.saveAndFlush(state);

            this.metrics.updateProjectionState(AuthProjectionStateStatus.REBUILDING, nextEpoch);
            log.info("Elected Auth projection recovery coordinator '{}' with epoch={}", this.coordinatorId, nextEpoch);
            return Optional.of(nextEpoch);
        });
    }

    private boolean rebuildSnapshot(final long epoch) {
        long windowMs = Math.max(1L, this.tokenBlacklistService.getEffectiveRevocationWindowMillis());
        Instant cutoff = Instant.now().minusMillis(windowMs);

        // 1. Rebuild revoked TokenFamilies in keyset batches
        String afterFamilyId = null;
        while (true) {
            final String cursor = afterFamilyId;
            List<TokenFamily> batch = this.readOnlyTx.execute(status ->
                    this.tokenFamilyRepository.findRevokedForProjectionBatch(
                            cutoff, cursor, PageRequest.of(0, this.snapshotBatchSize)));
            if (batch == null || batch.isEmpty()) {
                break;
            }
            if (!renewLease(epoch)) {
                return false;
            }
            Instant now = Instant.now();
            for (TokenFamily family : batch) {
                long ttlMs = computeRemainingTtlMillis(family.getRevokedAt(), windowMs, now);
                if (ttlMs > 0) {
                    this.tokenBlacklistService.revokeFamily(family.getFamilyId(), ttlMs);
                }
            }
            afterFamilyId = batch.get(batch.size() - 1).getFamilyId();
            if (batch.size() < this.snapshotBatchSize) {
                break;
            }
        }

        // 2. Rebuild versioned Users (tokenVersion > 0) in keyset batches
        Integer afterUserId = null;
        while (true) {
            final Integer cursor = afterUserId;
            List<User> batch = this.readOnlyTx.execute(status ->
                    this.userRepository.findVersionedUsersForProjectionBatch(
                            cutoff, cursor, PageRequest.of(0, this.snapshotBatchSize)));
            if (batch == null || batch.isEmpty()) {
                break;
            }
            if (!renewLease(epoch)) {
                return false;
            }
            Instant now = Instant.now();
            for (User user : batch) {
                long ttlMs = computeRemainingTtlMillis(user.getTokenVersionUpdatedAt(), windowMs, now);
                if (ttlMs > 0) {
                    this.tokenBlacklistService.updateMinTokenVersion(user.getId(), user.getTokenVersion(), ttlMs);
                }
            }
            afterUserId = batch.get(batch.size() - 1).getId();
            if (batch.size() < this.snapshotBatchSize) {
                break;
            }
        }

        return renewLease(epoch);
    }

    private boolean renewLease(final long epoch) {
        Integer updated = this.requiresNewTx.execute(status -> {
            Instant dbNow = findDbNow();
            return this.projectionStateRepository.renewLeaseIfOwner(
                    epoch,
                    this.coordinatorId,
                    AuthProjectionStateStatus.REBUILDING,
                    dbNow.plusMillis(this.leaseDurationMs),
                    dbNow
            );
        });
        return updated != null && updated == 1;
    }

    private BarrierOutcome executeBarrierCutoverTx(final long epoch) {
        BarrierOutcome outcome = this.requiresNewTx.execute(status -> {
            Instant dbNow = findDbNow();
            // Acquire X-lock on singleton row: waits for all in-flight S-lock revocation TXs to commit
            AuthProjectionState state = this.projectionStateRepository.findSingletonForUpdate().orElse(null);
            if (state == null
                    || state.getEpoch() != epoch
                    || !this.coordinatorId.equals(state.getCoordinatorId())
                    || state.getState() != AuthProjectionStateStatus.REBUILDING
                    || state.getLeaseUntil() == null
                    || !state.getLeaseUntil().isAfter(dbNow)) {
                log.warn("Barrier TX aborted: coordinator '{}' no longer owns active REBUILDING lease at epoch={}",
                        this.coordinatorId, epoch);
                return new BarrierOutcome(BarrierDecision.ABORT, null);
            }

            long remainingActive = this.outboxRepository.countByStatusInAndExpiresAtAfter(ACTIVE_OUTBOX_STATUSES, dbNow);
            if (remainingActive > 0) {
                return new BarrierOutcome(BarrierDecision.RETRY_DRAIN, null);
            }

            long deadFamilies = this.outboxRepository.countByStatusAndEventTypeAndExpiresAtAfter(
                    AuthRevocationOutboxStatus.DEAD,
                    AuthRevocationOutboxEventType.REVOKE_FAMILY,
                    dbNow
            );
            if (deadFamilies > this.degradedDeadThreshold) {
                log.error("Barrier TX refused cutover at epoch={}: {} unexpired DEAD REVOKE_FAMILY rows exceed threshold {}",
                        epoch, deadFamilies, this.degradedDeadThreshold);
                return new BarrierOutcome(BarrierDecision.ABORT, null);
            }

            AuthProjectionStateStatus targetState = deadFamilies == 0
                    ? AuthProjectionStateStatus.READY
                    : AuthProjectionStateStatus.DEGRADED;

            state.setState(AuthProjectionStateStatus.CUTTING_OVER);
            state.setPendingTargetState(targetState);
            state.setLeaseUntil(dbNow.plusMillis(this.leaseDurationMs));
            state.setUpdatedAt(dbNow);
            this.projectionStateRepository.saveAndFlush(state);

            this.metrics.updateProjectionState(AuthProjectionStateStatus.CUTTING_OVER, epoch);
            return new BarrierOutcome(
                    targetState == AuthProjectionStateStatus.READY
                            ? BarrierDecision.PROCEED_READY
                            : BarrierDecision.PROCEED_DEGRADED,
                    targetState
            );
        });
        return outcome != null ? outcome : new BarrierOutcome(BarrierDecision.ABORT, null);
    }

    private boolean finalizeCutover(final long epoch, final AuthProjectionStateStatus targetState) {
        Integer updated = this.requiresNewTx.execute(status -> {
            Instant dbNow = findDbNow();
            return this.projectionStateRepository.finalizeCutoverIfOwner(
                    epoch,
                    this.coordinatorId,
                    AuthProjectionStateStatus.CUTTING_OVER,
                    targetState,
                    dbNow
            );
        });
        return updated != null && updated == 1;
    }

    private AuthProjectionStateStatus readCurrentDbState() {
        AuthProjectionStateStatus status = this.readOnlyTx.execute(tx ->
                this.projectionStateRepository.findById(AuthProjectionState.SINGLETON_ID)
                        .map(AuthProjectionState::getState)
                        .orElse(AuthProjectionStateStatus.UNINITIALIZED));
        return status != null ? status : AuthProjectionStateStatus.UNINITIALIZED;
    }

    private Instant findDbNow() {
        Timestamp ts = this.projectionStateRepository.findDbCurrentTimestamp();
        return ts != null ? ts.toInstant() : Instant.now();
    }

    private long computeRemainingTtlMillis(final Instant timestamp, final long windowMs, final Instant now) {
        if (timestamp == null) {
            // Conservative fallback for legacy rows with NULL revocation timestamp: assign full window
            return windowMs;
        }
        return Duration.between(now, timestamp.plusMillis(windowMs)).toMillis();
    }

    private void sleepQuietly(final long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
