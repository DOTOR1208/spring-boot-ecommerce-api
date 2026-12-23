package com.ecommerce.service;

import java.time.Instant;

import com.ecommerce.model.AuthRevocationOutboxEventType;

public interface AuthRevocationOutboxService {

    /**
     * Enqueues a family revocation outbox event inside the caller's active DB transaction
     * and schedules an after-commit Fast Path write to Auth Redis.
     */
    void enqueueFamilyRevocation(String familyId, Instant revokedAt);

    /**
     * Enqueues a user minimum tokenVersion outbox event inside the caller's active DB transaction
     * and schedules an after-commit Fast Path write to Auth Redis.
     */
    void enqueueUserMinTokenVersion(Integer userId, long newVersion, Instant updatedAt);

    /**
     * Dispatches a single outbox payload to Auth Redis with Micrometer latency/error instrumentation.
     * MUST be called outside any open database transaction.
     */
    void dispatchToRedis(AuthRevocationOutboxEventType eventType, String targetKey, Long targetVersion, long ttlMillis);
}
