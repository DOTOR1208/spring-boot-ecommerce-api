package com.ecommerce.repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.ecommerce.model.AuthRevocationOutbox;
import com.ecommerce.model.AuthRevocationOutboxEventType;
import com.ecommerce.model.AuthRevocationOutboxStatus;

@Repository
public interface AuthRevocationOutboxRepository extends JpaRepository<AuthRevocationOutbox, Long> {

    @Query(value = "SELECT * FROM auth_revocation_outbox "
            + "WHERE (status = 'PENDING' AND next_retry_at <= :now) "
            + "   OR (status = 'PROCESSING' AND lease_until <= :now) "
            + "ORDER BY id ASC "
            + "LIMIT :batchSize "
            + "FOR UPDATE SKIP LOCKED", nativeQuery = true)
    List<AuthRevocationOutbox> findClaimableBatchForUpdate(
            @Param("now") Instant now,
            @Param("batchSize") int batchSize);

    @Query(value = "SELECT * FROM auth_revocation_outbox "
            + "WHERE (status = 'PENDING' AND expires_at > :now) "
            + "   OR (status = 'PROCESSING' AND lease_until <= :now) "
            + "ORDER BY id ASC "
            + "LIMIT :batchSize "
            + "FOR UPDATE SKIP LOCKED", nativeQuery = true)
    List<AuthRevocationOutbox> findRecoveryDrainBatchForUpdate(
            @Param("now") Instant now,
            @Param("batchSize") int batchSize);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE AuthRevocationOutbox o "
            + "SET o.status = :processedStatus, o.processedAt = :processedAt, o.lastError = NULL "
            + "WHERE o.id = :id AND o.status = :pendingStatus AND o.claimToken IS NULL")
    int markProcessedFromPending(
            @Param("id") Long id,
            @Param("pendingStatus") AuthRevocationOutboxStatus pendingStatus,
            @Param("processedStatus") AuthRevocationOutboxStatus processedStatus,
            @Param("processedAt") Instant processedAt);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE AuthRevocationOutbox o "
            + "SET o.status = :expiredStatus, o.processedAt = :now "
            + "WHERE o.id = :id AND o.status = :pendingStatus AND o.claimToken IS NULL "
            + "  AND o.expiresAt <= :now")
    int markExpiredFromPending(
            @Param("id") Long id,
            @Param("pendingStatus") AuthRevocationOutboxStatus pendingStatus,
            @Param("expiredStatus") AuthRevocationOutboxStatus expiredStatus,
            @Param("now") Instant now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE AuthRevocationOutbox o "
            + "SET o.status = :processedStatus, o.processedAt = :processedAt, "
            + "    o.claimToken = NULL, o.leaseUntil = NULL, o.lastError = NULL "
            + "WHERE o.id = :id AND o.status = :expectedStatus AND o.claimToken = :claimToken")
    int markProcessedIfClaimed(
            @Param("id") Long id,
            @Param("expectedStatus") AuthRevocationOutboxStatus expectedStatus,
            @Param("claimToken") String claimToken,
            @Param("processedStatus") AuthRevocationOutboxStatus processedStatus,
            @Param("processedAt") Instant processedAt);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE AuthRevocationOutbox o "
            + "SET o.status = :expiredStatus, o.processedAt = :now, "
            + "    o.claimToken = NULL, o.leaseUntil = NULL "
            + "WHERE o.id = :id AND o.status = :expectedStatus AND o.claimToken = :claimToken "
            + "  AND o.expiresAt <= :now")
    int markExpiredIfClaimed(
            @Param("id") Long id,
            @Param("expectedStatus") AuthRevocationOutboxStatus expectedStatus,
            @Param("claimToken") String claimToken,
            @Param("expiredStatus") AuthRevocationOutboxStatus expiredStatus,
            @Param("now") Instant now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE AuthRevocationOutbox o "
            + "SET o.status = :pendingStatus, o.retryCount = :nextRetryCount, "
            + "    o.nextRetryAt = :nextRetryAt, o.lastError = :lastError, "
            + "    o.claimToken = NULL, o.leaseUntil = NULL "
            + "WHERE o.id = :id AND o.status = :expectedStatus AND o.claimToken = :claimToken")
    int rescheduleIfClaimed(
            @Param("id") Long id,
            @Param("expectedStatus") AuthRevocationOutboxStatus expectedStatus,
            @Param("claimToken") String claimToken,
            @Param("pendingStatus") AuthRevocationOutboxStatus pendingStatus,
            @Param("nextRetryCount") int nextRetryCount,
            @Param("nextRetryAt") Instant nextRetryAt,
            @Param("lastError") String lastError);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE AuthRevocationOutbox o "
            + "SET o.status = :deadStatus, o.retryCount = :nextRetryCount, "
            + "    o.lastError = :lastError, o.claimToken = NULL, o.leaseUntil = NULL "
            + "WHERE o.id = :id AND o.status = :expectedStatus AND o.claimToken = :claimToken")
    int markDeadIfClaimed(
            @Param("id") Long id,
            @Param("expectedStatus") AuthRevocationOutboxStatus expectedStatus,
            @Param("claimToken") String claimToken,
            @Param("deadStatus") AuthRevocationOutboxStatus deadStatus,
            @Param("nextRetryCount") int nextRetryCount,
            @Param("lastError") String lastError);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM AuthRevocationOutbox o "
            + "WHERE o.status IN (:terminalStatuses) AND o.processedAt < :cutoff")
    int deleteTerminalOlderThan(
            @Param("terminalStatuses") Collection<AuthRevocationOutboxStatus> terminalStatuses,
            @Param("cutoff") Instant cutoff);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM AuthRevocationOutbox o "
            + "WHERE o.status = :deadStatus AND o.expiresAt <= :now AND o.createdAt < :cutoff")
    int deleteExpiredDeadOlderThan(
            @Param("deadStatus") AuthRevocationOutboxStatus deadStatus,
            @Param("now") Instant now,
            @Param("cutoff") Instant cutoff);

    long countByStatusIn(Collection<AuthRevocationOutboxStatus> statuses);

    long countByStatusInAndExpiresAtAfter(Collection<AuthRevocationOutboxStatus> statuses, Instant now);

    long countByStatusAndExpiresAtAfter(AuthRevocationOutboxStatus status, Instant now);

    long countByStatusAndEventTypeAndExpiresAtAfter(
            AuthRevocationOutboxStatus status,
            AuthRevocationOutboxEventType eventType,
            Instant now);

    @Query("SELECT DISTINCT o.targetKey FROM AuthRevocationOutbox o "
            + "WHERE o.eventType = :eventType "
            + "  AND o.status IN (:statuses) "
            + "  AND o.expiresAt > :now")
    Set<String> findTargetKeysByEventTypeAndStatusInAndExpiresAtAfter(
            @Param("eventType") AuthRevocationOutboxEventType eventType,
            @Param("statuses") Collection<AuthRevocationOutboxStatus> statuses,
            @Param("now") Instant now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE AuthRevocationOutbox o "
            + "SET o.status = :pendingStatus, o.retryCount = 0, o.nextRetryAt = :now, "
            + "    o.claimToken = NULL, o.leaseUntil = NULL, o.lastError = NULL "
            + "WHERE o.status = :deadStatus AND o.expiresAt > :now")
    int requeueUnexpiredDeadEvents(
            @Param("deadStatus") AuthRevocationOutboxStatus deadStatus,
            @Param("pendingStatus") AuthRevocationOutboxStatus pendingStatus,
            @Param("now") Instant now);

    @Query("SELECT MIN(o.createdAt) FROM AuthRevocationOutbox o WHERE o.status IN (:statuses)")
    Optional<Instant> findOldestCreatedAtByStatusIn(
            @Param("statuses") Collection<AuthRevocationOutboxStatus> statuses);

    List<AuthRevocationOutbox> findByTargetKeyOrderByIdAsc(String targetKey);
}
