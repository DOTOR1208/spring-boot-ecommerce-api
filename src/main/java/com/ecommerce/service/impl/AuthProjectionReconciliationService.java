package com.ecommerce.service.impl;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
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

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
public class AuthProjectionReconciliationService {

    private static final EnumSet<AuthRevocationOutboxStatus> EXPLAINED_MISSING_STATUSES = EnumSet.of(
            AuthRevocationOutboxStatus.PENDING,
            AuthRevocationOutboxStatus.PROCESSING,
            AuthRevocationOutboxStatus.DEAD
    );

    private final AuthProjectionStateRepository projectionStateRepository;
    private final TokenFamilyRepository tokenFamilyRepository;
    private final UserRepository userRepository;
    private final AuthRevocationOutboxRepository outboxRepository;
    private final TokenBlacklistService tokenBlacklistService;
    private final AuthProjectionRecoveryService recoveryService;
    private final AuthRevocationMetrics metrics;
    private final TransactionTemplate requiresNewTx;
    private final TransactionTemplate readOnlyTx;

    @Value("${app.auth.projection.reconciliation.enabled:true}")
    private boolean reconciliationEnabled = true;

    @Value("${app.auth.projection.snapshot-batch-size:500}")
    private int auditBatchSize = 500;

    @Value("${app.auth.projection.degraded-dead-threshold:50}")
    private int degradedDeadThreshold = 50;

    public AuthProjectionReconciliationService(
            final AuthProjectionStateRepository projectionStateRepository,
            final TokenFamilyRepository tokenFamilyRepository,
            final UserRepository userRepository,
            final AuthRevocationOutboxRepository outboxRepository,
            final TokenBlacklistService tokenBlacklistService,
            final AuthProjectionRecoveryService recoveryService,
            final AuthRevocationMetrics metrics,
            final PlatformTransactionManager transactionManager) {
        this.projectionStateRepository = projectionStateRepository;
        this.tokenFamilyRepository = tokenFamilyRepository;
        this.userRepository = userRepository;
        this.outboxRepository = outboxRepository;
        this.tokenBlacklistService = tokenBlacklistService;
        this.recoveryService = recoveryService;
        this.metrics = metrics;

        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        this.readOnlyTx = new TransactionTemplate(transactionManager);
        this.readOnlyTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readOnlyTx.setReadOnly(true);
    }

    @Scheduled(fixedDelayString = "${app.auth.projection.reconciliation.delay-ms:15000}")
    public void scheduledReconcile() {
        if (!this.reconciliationEnabled) {
            return;
        }
        try {
            reconcileOnce();
        } catch (RuntimeException ex) {
            log.error("Auth projection reconciliation audit failed: {}", ex.getMessage(), ex);
        }
    }

    /**
     * Audit-Only reconciliation pass:
     * 1. Skips immediately if DB state is not READY or DEGRADED (never runs concurrently with Recovery).
     * 2. Verifies Auth Redis metadata matches DB epoch & state; if missing/mismatched -> triggers full Recovery.
     * 3. Audits unexpired DB revocations against Redis; ANY unexplained missing key (unknown-scope drift)
     *    triggers immediate full Recovery (epoch + 1) rather than silently patching a single key.
     * 4. Synchronizes READY <-> DEGRADED (epoch-fenced) based on unexpired DEAD REVOKE_FAMILY count.
     *
     * @return {@code true} if unknown-scope drift or escalation triggered Recovery
     */
    public boolean reconcileOnce() {
        AuthProjectionState dbState = this.readOnlyTx.execute(tx ->
                this.projectionStateRepository.findById(AuthProjectionState.SINGLETON_ID).orElse(null));
        if (dbState == null
                || (dbState.getState() != AuthProjectionStateStatus.READY
                        && dbState.getState() != AuthProjectionStateStatus.DEGRADED)) {
            return false;
        }

        long expectedEpoch = dbState.getEpoch();
        AuthProjectionStateStatus currentState = dbState.getState();

        Optional<String> redisState = this.tokenBlacklistService.getProjectionState();
        Optional<Long> redisEpoch = this.tokenBlacklistService.getProjectionEpoch();
        if (redisEpoch.isEmpty()
                || redisEpoch.get() != expectedEpoch
                || redisState.isEmpty()
                || (!AuthProjectionStateStatus.READY.name().equals(redisState.get())
                        && !AuthProjectionStateStatus.DEGRADED.name().equals(redisState.get()))) {
            log.warn("Reconciliation detected Redis metadata mismatch (dbState={}, dbEpoch={}, redisState={}, redisEpoch={}); triggering full recovery",
                    currentState, expectedEpoch, redisState.orElse("nil"), redisEpoch.map(String::valueOf).orElse("nil"));
            this.metrics.recordDriftDetected();
            this.recoveryService.runRecovery();
            return true;
        }

        if (detectUnknownScopeDrift()) {
            this.metrics.recordDriftDetected();
            this.recoveryService.runRecovery();
            return true;
        }

        return syncReadyDegradedState(expectedEpoch, currentState);
    }

    private boolean detectUnknownScopeDrift() {
        long windowMs = Math.max(1L, this.tokenBlacklistService.getEffectiveRevocationWindowMillis());
        Instant now = Instant.now();
        Instant cutoff = now.minusMillis(windowMs);

        // 1. Audit revoked TokenFamilies
        Set<String> explainedFamilies = this.readOnlyTx.execute(tx ->
                this.outboxRepository.findTargetKeysByEventTypeAndStatusInAndExpiresAtAfter(
                        AuthRevocationOutboxEventType.REVOKE_FAMILY,
                        EXPLAINED_MISSING_STATUSES,
                        now));
        Set<String> safeExplainedFamilies = explainedFamilies != null ? explainedFamilies : Set.of();

        String afterFamilyId = null;
        while (true) {
            final String cursor = afterFamilyId;
            List<TokenFamily> batch = this.readOnlyTx.execute(tx ->
                    this.tokenFamilyRepository.findRevokedForProjectionBatch(
                            cutoff, cursor, PageRequest.of(0, this.auditBatchSize)));
            if (batch == null || batch.isEmpty()) {
                break;
            }
            List<String> fidsToCheck = new ArrayList<>();
            for (TokenFamily family : batch) {
                if (isCoveredByUserTokenVersion(family)) {
                    // User-wide revocation (logoutAll/changePassword/deleteUser/changeRoles) relies on
                    // auth:min-token-version:{userId}, which is audited in step 2 below.
                    continue;
                }
                if (!safeExplainedFamilies.contains(family.getFamilyId())) {
                    fidsToCheck.add(family.getFamilyId());
                }
            }
            if (!fidsToCheck.isEmpty()) {
                List<Boolean> present = this.tokenBlacklistService.checkFamiliesPresent(fidsToCheck);
                for (int i = 0; i < fidsToCheck.size(); i++) {
                    if (!Boolean.TRUE.equals(present.get(i))) {
                        log.error("DRIFT AUDIT ALERT (R9): Missing Auth Redis revoked-family marker for family '{}' "
                                + "with no pending/dead outbox row; triggering full rebuild", fidsToCheck.get(i));
                        return true;
                    }
                }
            }
            afterFamilyId = batch.get(batch.size() - 1).getFamilyId();
            if (batch.size() < this.auditBatchSize) {
                break;
            }
        }

        // 2. Audit versioned Users
        Set<String> explainedUsers = this.readOnlyTx.execute(tx ->
                this.outboxRepository.findTargetKeysByEventTypeAndStatusInAndExpiresAtAfter(
                        AuthRevocationOutboxEventType.UPDATE_MIN_TOKEN_VERSION,
                        EXPLAINED_MISSING_STATUSES,
                        now));
        Set<String> safeExplainedUsers = explainedUsers != null ? explainedUsers : Set.of();

        Integer afterUserId = null;
        while (true) {
            final Integer cursor = afterUserId;
            List<User> batch = this.readOnlyTx.execute(tx ->
                    this.userRepository.findVersionedUsersForProjectionBatch(
                            cutoff, cursor, PageRequest.of(0, this.auditBatchSize)));
            if (batch == null || batch.isEmpty()) {
                break;
            }
            List<User> usersToCheck = new ArrayList<>();
            List<Integer> userIds = new ArrayList<>();
            for (User user : batch) {
                if (!safeExplainedUsers.contains(String.valueOf(user.getId()))) {
                    usersToCheck.add(user);
                    userIds.add(user.getId());
                }
            }
            if (!userIds.isEmpty()) {
                List<Long> redisVersions = this.tokenBlacklistService.getMinTokenVersions(userIds);
                for (int i = 0; i < usersToCheck.size(); i++) {
                    Long redisVer = redisVersions.get(i);
                    long dbVer = usersToCheck.get(i).getTokenVersion();
                    if (redisVer == null || redisVer < dbVer) {
                        log.error("DRIFT AUDIT ALERT (R9): Missing or stale Auth Redis min-token-version for userId={} "
                                + "(redis={}, db={}); triggering full rebuild", userIds.get(i), redisVer, dbVer);
                        return true;
                    }
                }
            }
            afterUserId = batch.get(batch.size() - 1).getId();
            if (batch.size() < this.auditBatchSize) {
                break;
            }
        }

        return false;
    }

    private boolean syncReadyDegradedState(final long expectedEpoch, final AuthProjectionStateStatus currentState) {
        Long deadCount = this.readOnlyTx.execute(tx -> {
            Instant dbNow = findDbNow();
            return this.outboxRepository.countByStatusAndEventTypeAndExpiresAtAfter(
                    AuthRevocationOutboxStatus.DEAD,
                    AuthRevocationOutboxEventType.REVOKE_FAMILY,
                    dbNow);
        });
        long unexpiredDeadFamilies = deadCount != null ? deadCount : 0L;

        if (unexpiredDeadFamilies > this.degradedDeadThreshold) {
            log.error("Unexpired DEAD REVOKE_FAMILY count {} exceeds threshold {}; escalating to REBUILDING (503)",
                    unexpiredDeadFamilies, this.degradedDeadThreshold);
            this.recoveryService.runRecovery();
            return true;
        }

        AuthProjectionStateStatus desiredState = unexpiredDeadFamilies > 0
                ? AuthProjectionStateStatus.DEGRADED
                : AuthProjectionStateStatus.READY;
        if (desiredState == currentState) {
            return false;
        }

        boolean redisUpdated = this.tokenBlacklistService.transitionProjectionState(
                expectedEpoch, currentState, desiredState);
        if (!redisUpdated) {
            log.warn("Fenced Redis transition {} -> {} rejected at epoch={}; skipping DB update",
                    currentState, desiredState, expectedEpoch);
            return false;
        }

        Integer dbUpdated = this.requiresNewTx.execute(tx -> {
            Instant dbNow = findDbNow();
            return this.projectionStateRepository.transitionReadyDegradedIfEpochMatches(
                    expectedEpoch, currentState, desiredState, dbNow);
        });
        if (dbUpdated != null && dbUpdated == 1) {
            this.metrics.updateProjectionState(desiredState, expectedEpoch);
            log.info("Auth projection transitioned {} -> {} at epoch={} (unexpired DEAD family count={})",
                    currentState, desiredState, expectedEpoch, unexpiredDeadFamilies);
        }
        return false;
    }

    private boolean isCoveredByUserTokenVersion(final TokenFamily family) {
        User owner = family.getUser();
        if (owner == null || owner.getTokenVersion() <= 0L) {
            return false;
        }
        Instant familyRevokedAt = family.getRevokedAt();
        Instant userTvUpdatedAt = owner.getTokenVersionUpdatedAt();
        return familyRevokedAt != null
                && userTvUpdatedAt != null
                && !familyRevokedAt.isAfter(userTvUpdatedAt);
    }

    private Instant findDbNow() {
        Timestamp ts = this.projectionStateRepository.findDbCurrentTimestamp();
        return ts != null ? ts.toInstant() : Instant.now();
    }
}
