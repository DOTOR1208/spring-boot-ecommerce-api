package com.ecommerce.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.ecommerce.model.AuthProjectionState;
import com.ecommerce.model.AuthProjectionStateStatus;

import jakarta.persistence.LockModeType;

@Repository
public interface AuthProjectionStateRepository extends JpaRepository<AuthProjectionState, Integer> {

    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT s FROM AuthProjectionState s WHERE s.id = 1")
    Optional<AuthProjectionState> findSingletonForShare();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM AuthProjectionState s WHERE s.id = 1")
    Optional<AuthProjectionState> findSingletonForUpdate();

    @Query(value = "SELECT CURRENT_TIMESTAMP(3)", nativeQuery = true)
    Timestamp findDbCurrentTimestamp();

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE AuthProjectionState s "
            + "SET s.leaseUntil = :newLeaseUntil, s.updatedAt = :now "
            + "WHERE s.id = 1 AND s.epoch = :expectedEpoch "
            + "  AND s.coordinatorId = :coordinatorId "
            + "  AND s.state = :expectedState "
            + "  AND s.leaseUntil > :now")
    int renewLeaseIfOwner(
            @Param("expectedEpoch") long expectedEpoch,
            @Param("coordinatorId") String coordinatorId,
            @Param("expectedState") AuthProjectionStateStatus expectedState,
            @Param("newLeaseUntil") Instant newLeaseUntil,
            @Param("now") Instant now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE AuthProjectionState s "
            + "SET s.state = :targetState, s.pendingTargetState = NULL, "
            + "    s.lastRebuiltAt = :now, s.updatedAt = :now "
            + "WHERE s.id = 1 AND s.epoch = :expectedEpoch "
            + "  AND s.coordinatorId = :coordinatorId "
            + "  AND s.state = :cuttingOverState")
    int finalizeCutoverIfOwner(
            @Param("expectedEpoch") long expectedEpoch,
            @Param("coordinatorId") String coordinatorId,
            @Param("cuttingOverState") AuthProjectionStateStatus cuttingOverState,
            @Param("targetState") AuthProjectionStateStatus targetState,
            @Param("now") Instant now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE AuthProjectionState s "
            + "SET s.state = :targetState, s.updatedAt = :now "
            + "WHERE s.id = 1 AND s.epoch = :expectedEpoch AND s.state = :expectedState")
    int transitionReadyDegradedIfEpochMatches(
            @Param("expectedEpoch") long expectedEpoch,
            @Param("expectedState") AuthProjectionStateStatus expectedState,
            @Param("targetState") AuthProjectionStateStatus targetState,
            @Param("now") Instant now);
}
