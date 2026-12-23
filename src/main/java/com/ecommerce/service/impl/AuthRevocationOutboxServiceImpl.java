package com.ecommerce.service.impl;

import java.time.Duration;
import java.time.Instant;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import com.ecommerce.metrics.AuthRevocationMetrics;
import com.ecommerce.model.AuthRevocationOutbox;
import com.ecommerce.model.AuthRevocationOutboxEventType;
import com.ecommerce.model.AuthRevocationOutboxStatus;
import com.ecommerce.repository.AuthRevocationOutboxRepository;
import com.ecommerce.service.AuthRevocationOutboxService;
import com.ecommerce.service.TokenBlacklistService;
import com.ecommerce.utils.TransactionUtils;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class AuthRevocationOutboxServiceImpl implements AuthRevocationOutboxService {

    private final AuthRevocationOutboxRepository outboxRepository;
    private final TokenBlacklistService tokenBlacklistService;
    private final AuthRevocationMetrics metrics;
    private final TransactionTemplate requiresNewTx;

    public AuthRevocationOutboxServiceImpl(
            final AuthRevocationOutboxRepository outboxRepository,
            final TokenBlacklistService tokenBlacklistService,
            final AuthRevocationMetrics metrics,
            final PlatformTransactionManager transactionManager) {
        this.outboxRepository = outboxRepository;
        this.tokenBlacklistService = tokenBlacklistService;
        this.metrics = metrics;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueueFamilyRevocation(final String familyId, final Instant revokedAt) {
        if (!StringUtils.hasText(familyId)) {
            return;
        }
        Instant now = Instant.now();
        Instant effectiveRevokedAt = revokedAt != null ? revokedAt : now;
        Instant expiresAt = computeExpiresAt(effectiveRevokedAt);

        AuthRevocationOutbox event = AuthRevocationOutbox.builder()
                .eventType(AuthRevocationOutboxEventType.REVOKE_FAMILY)
                .targetKey(familyId)
                .targetVersion(null)
                .expiresAt(expiresAt)
                .status(AuthRevocationOutboxStatus.PENDING)
                .retryCount(0)
                .nextRetryAt(now)
                .createdAt(now)
                .build();

        AuthRevocationOutbox saved = this.outboxRepository.save(event);
        this.metrics.recordEnqueued(AuthRevocationOutboxEventType.REVOKE_FAMILY);

        final Long outboxId = saved.getId();
        TransactionUtils.afterCommit(() -> executeFastPath(
                outboxId,
                AuthRevocationOutboxEventType.REVOKE_FAMILY,
                familyId,
                null,
                expiresAt
        ));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueueUserMinTokenVersion(final Integer userId, final long newVersion, final Instant updatedAt) {
        if (userId == null || userId <= 0 || newVersion < 0) {
            return;
        }
        Instant now = Instant.now();
        Instant effectiveUpdatedAt = updatedAt != null ? updatedAt : now;
        Instant expiresAt = computeExpiresAt(effectiveUpdatedAt);
        String targetKey = String.valueOf(userId);

        AuthRevocationOutbox event = AuthRevocationOutbox.builder()
                .eventType(AuthRevocationOutboxEventType.UPDATE_MIN_TOKEN_VERSION)
                .targetKey(targetKey)
                .targetVersion(newVersion)
                .expiresAt(expiresAt)
                .status(AuthRevocationOutboxStatus.PENDING)
                .retryCount(0)
                .nextRetryAt(now)
                .createdAt(now)
                .build();

        AuthRevocationOutbox saved = this.outboxRepository.save(event);
        this.metrics.recordEnqueued(AuthRevocationOutboxEventType.UPDATE_MIN_TOKEN_VERSION);

        final Long outboxId = saved.getId();
        TransactionUtils.afterCommit(() -> executeFastPath(
                outboxId,
                AuthRevocationOutboxEventType.UPDATE_MIN_TOKEN_VERSION,
                targetKey,
                newVersion,
                expiresAt
        ));
    }

    @Override
    public void dispatchToRedis(
            final AuthRevocationOutboxEventType eventType,
            final String targetKey,
            final Long targetVersion,
            final long ttlMillis) {
        if (ttlMillis <= 0) {
            return;
        }
        String operation = eventType == AuthRevocationOutboxEventType.REVOKE_FAMILY
                ? "revoke_family"
                : "update_min_token_version";
        long startNanos = System.nanoTime();
        try {
            if (eventType == AuthRevocationOutboxEventType.REVOKE_FAMILY) {
                this.tokenBlacklistService.revokeFamily(targetKey, ttlMillis);
            } else if (eventType == AuthRevocationOutboxEventType.UPDATE_MIN_TOKEN_VERSION) {
                if (targetVersion == null || targetVersion < 0) {
                    throw new IllegalArgumentException("Missing or negative targetVersion for UPDATE_MIN_TOKEN_VERSION");
                }
                Integer userId = Integer.valueOf(targetKey);
                this.tokenBlacklistService.updateMinTokenVersion(userId, targetVersion, ttlMillis);
            } else {
                throw new IllegalArgumentException("Unsupported outbox event type: " + eventType);
            }
        } catch (RuntimeException ex) {
            this.metrics.recordRedisError(operation);
            throw ex;
        } finally {
            this.metrics.recordRedisWriteDuration(operation, System.nanoTime() - startNanos);
        }
    }

    private void executeFastPath(
            final Long outboxId,
            final AuthRevocationOutboxEventType eventType,
            final String targetKey,
            final Long targetVersion,
            final Instant expiresAt) {
        Instant now = Instant.now();
        long remainingTtlMs = Duration.between(now, expiresAt).toMillis();
        if (remainingTtlMs <= 0) {
            markExpiredFromPendingSafe(outboxId, now);
            return;
        }

        try {
            dispatchToRedis(eventType, targetKey, targetVersion, remainingTtlMs);
        } catch (RuntimeException ex) {
            this.metrics.recordFastPathFailure();
            log.warn("Auth outbox fast path failed for event id={} ({} target={}); leaving PENDING for poller retry: {}",
                    outboxId, eventType, targetKey, ex.getMessage());
            return;
        }

        this.metrics.recordFastPathSuccess();
        markProcessedFromPendingSafe(outboxId, Instant.now());
    }

    private void markProcessedFromPendingSafe(final Long outboxId, final Instant processedAt) {
        if (outboxId == null) {
            return;
        }
        try {
            Integer updated = this.requiresNewTx.execute(status -> this.outboxRepository.markProcessedFromPending(
                    outboxId,
                    AuthRevocationOutboxStatus.PENDING,
                    AuthRevocationOutboxStatus.PROCESSED,
                    processedAt
            ));
            if (updated != null && updated == 1) {
                this.metrics.recordProcessed("fastpath");
            }
        } catch (RuntimeException ex) {
            log.warn("Auth outbox fast path wrote Redis successfully but failed to mark event id={} PROCESSED "
                    + "(poller will reconcile idempotently): {}", outboxId, ex.getMessage());
        }
    }

    private void markExpiredFromPendingSafe(final Long outboxId, final Instant now) {
        if (outboxId == null) {
            return;
        }
        try {
            Integer updated = this.requiresNewTx.execute(status -> this.outboxRepository.markExpiredFromPending(
                    outboxId,
                    AuthRevocationOutboxStatus.PENDING,
                    AuthRevocationOutboxStatus.EXPIRED,
                    now
            ));
            if (updated != null && updated == 1) {
                this.metrics.recordExpired();
            }
        } catch (RuntimeException ex) {
            log.warn("Failed to mark expired outbox event id={} EXPIRED on fast path: {}", outboxId, ex.getMessage());
        }
    }

    private Instant computeExpiresAt(final Instant baseTimestamp) {
        long windowMs = Math.max(1L, this.tokenBlacklistService.getEffectiveRevocationWindowMillis());
        return baseTimestamp.plusMillis(windowMs);
    }
}
