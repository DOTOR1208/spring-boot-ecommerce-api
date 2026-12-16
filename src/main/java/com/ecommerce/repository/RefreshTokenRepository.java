package com.ecommerce.repository;

import java.time.Instant;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.ecommerce.model.RefreshToken;
import com.ecommerce.model.User;

import jakarta.persistence.LockModeType;

@Repository
public interface RefreshTokenRepository extends JpaRepository<RefreshToken, Long> {

    record TokenLookupProjection(Integer userId, String familyId, Instant expiryDate) {
    }

    Optional<RefreshToken> findByTokenHash(String tokenHash);

    @Query("SELECT new com.ecommerce.repository.RefreshTokenRepository$TokenLookupProjection("
            + "rt.user.id, rt.familyId, rt.expiryDate) "
            + "FROM RefreshToken rt WHERE rt.tokenHash = :tokenHash")
    Optional<TokenLookupProjection> findMetadataByTokenHash(@Param("tokenHash") String tokenHash);

    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT rt FROM RefreshToken rt WHERE rt.tokenHash = :tokenHash")
    Optional<RefreshToken> findByTokenHashForShare(@Param("tokenHash") String tokenHash);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE RefreshToken rt SET rt.revoked = true "
            + "WHERE rt.tokenHash = :tokenHash AND rt.revoked = false AND rt.expiryDate > :now")
    int consumeActiveToken(@Param("tokenHash") String tokenHash, @Param("now") Instant now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE RefreshToken rt SET rt.revoked = true WHERE rt.user = :user AND rt.revoked = false")
    int revokeAllActiveByUser(@Param("user") User user);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE RefreshToken rt SET rt.revoked = true WHERE rt.familyId = :familyId AND rt.revoked = false")
    int revokeAllByFamilyId(@Param("familyId") String familyId);
}
