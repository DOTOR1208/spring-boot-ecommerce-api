package com.ecommerce.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.ecommerce.model.TokenFamily;
import com.ecommerce.model.User;

import jakarta.persistence.LockModeType;

@Repository
public interface TokenFamilyRepository extends JpaRepository<TokenFamily, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT tf FROM TokenFamily tf WHERE tf.familyId = :familyId")
    Optional<TokenFamily> findByFamilyIdForUpdate(@Param("familyId") String familyId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT tf FROM TokenFamily tf WHERE tf.user = :user AND tf.revoked = false ORDER BY tf.familyId ASC")
    List<TokenFamily> findAllActiveByUserForUpdate(@Param("user") User user);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE TokenFamily tf SET tf.revoked = true WHERE tf.user = :user AND tf.revoked = false")
    int revokeAllActiveByUser(@Param("user") User user);
}
