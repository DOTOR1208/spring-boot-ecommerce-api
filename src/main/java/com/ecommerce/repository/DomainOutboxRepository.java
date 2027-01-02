package com.ecommerce.repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.ecommerce.model.DomainOutboxEvent;
import com.ecommerce.model.DomainOutboxStatus;

@Repository
public interface DomainOutboxRepository extends JpaRepository<DomainOutboxEvent, Long> {

    @Query(value = "SELECT * FROM domain_outbox_events "
            + "WHERE (status = 'PENDING' AND next_retry_at <= :now) "
            + "   OR (status = 'PROCESSING' AND lease_until <= :now) "
            + "ORDER BY id ASC "
            + "LIMIT :batchSize "
            + "FOR UPDATE SKIP LOCKED", nativeQuery = true)
    List<DomainOutboxEvent> findClaimableBatchForUpdate(
            @Param("now") Instant now,
            @Param("batchSize") int batchSize);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE DomainOutboxEvent o "
            + "SET o.status = :publishedStatus, o.publishedAt = :publishedAt, o.lastError = NULL "
            + "WHERE o.id = :id AND o.status = :pendingStatus AND o.claimToken IS NULL")
    int markPublishedFromPending(
            @Param("id") Long id,
            @Param("pendingStatus") DomainOutboxStatus pendingStatus,
            @Param("publishedStatus") DomainOutboxStatus publishedStatus,
            @Param("publishedAt") Instant publishedAt);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE DomainOutboxEvent o "
            + "SET o.status = :publishedStatus, o.publishedAt = :publishedAt, "
            + "    o.claimToken = NULL, o.leaseUntil = NULL, o.lastError = NULL "
            + "WHERE o.id = :id AND o.status = :expectedStatus AND o.claimToken = :claimToken")
    int markPublishedIfClaimed(
            @Param("id") Long id,
            @Param("expectedStatus") DomainOutboxStatus expectedStatus,
            @Param("claimToken") String claimToken,
            @Param("publishedStatus") DomainOutboxStatus publishedStatus,
            @Param("publishedAt") Instant publishedAt);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE DomainOutboxEvent o "
            + "SET o.status = :pendingStatus, o.retryCount = :nextRetryCount, "
            + "    o.nextRetryAt = :nextRetryAt, o.lastError = :lastError, "
            + "    o.claimToken = NULL, o.leaseUntil = NULL "
            + "WHERE o.id = :id AND o.status = :expectedStatus AND o.claimToken = :claimToken")
    int rescheduleIfClaimed(
            @Param("id") Long id,
            @Param("expectedStatus") DomainOutboxStatus expectedStatus,
            @Param("claimToken") String claimToken,
            @Param("pendingStatus") DomainOutboxStatus pendingStatus,
            @Param("nextRetryCount") int nextRetryCount,
            @Param("nextRetryAt") Instant nextRetryAt,
            @Param("lastError") String lastError);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE DomainOutboxEvent o "
            + "SET o.status = :deadStatus, o.retryCount = :nextRetryCount, "
            + "    o.lastError = :lastError, o.claimToken = NULL, o.leaseUntil = NULL "
            + "WHERE o.id = :id AND o.status = :expectedStatus AND o.claimToken = :claimToken")
    int markDeadIfClaimed(
            @Param("id") Long id,
            @Param("expectedStatus") DomainOutboxStatus expectedStatus,
            @Param("claimToken") String claimToken,
            @Param("deadStatus") DomainOutboxStatus deadStatus,
            @Param("nextRetryCount") int nextRetryCount,
            @Param("lastError") String lastError);

    Optional<DomainOutboxEvent> findByEventId(String eventId);

    List<DomainOutboxEvent> findByAggregateTypeAndAggregateIdOrderByIdAsc(
            String aggregateType,
            String aggregateId);
}
