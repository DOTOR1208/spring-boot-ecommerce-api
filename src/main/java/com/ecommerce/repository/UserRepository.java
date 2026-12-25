package com.ecommerce.repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.ecommerce.model.User;

import jakarta.persistence.LockModeType;

@Repository
public interface UserRepository extends JpaRepository<User, Integer> {

    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT u FROM User u WHERE u.id = :id")
    Optional<User> findByIdForShare(@Param("id") Integer id);

    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT u FROM User u WHERE u.userName = :userName")
    Optional<User> findByUserNameForShare(@Param("userName") String userName);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.id = :id")
    Optional<User> findByIdForUpdate(@Param("id") Integer id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM User u WHERE u.userName = :userName")
    Optional<User> findByUserNameForUpdate(@Param("userName") String userName);

    @Override
    @EntityGraph(attributePaths = {"roles"})
    List<User> findAll();

    @Override
    @EntityGraph(attributePaths = {"roles"})
    Optional<User> findById(Integer id);

    @EntityGraph(attributePaths = {"roles"})
    Optional<User> findByUserName(String userName);

    Optional<User> findByEmail(String email);

    boolean existsByUserName(String userName);

    boolean existsByEmail(String email);

    @Override
    @EntityGraph(attributePaths = {"cart"})
    Page<User> findAll(Pageable pageable);

    Page<User> findByNameContaining(String name, Pageable pageable);

    @EntityGraph(attributePaths = {"cart"})
    Page<User> findByNameContainingIgnoreCase(String name, Pageable pageable);

    @Query("SELECT u FROM User u "
            + "WHERE u.tokenVersion > 0 "
            + "  AND (u.tokenVersionUpdatedAt IS NULL OR u.tokenVersionUpdatedAt >= :cutoff) "
            + "  AND (:afterUserId IS NULL OR u.id > :afterUserId) "
            + "ORDER BY u.id ASC")
    List<User> findVersionedUsersForProjectionBatch(
            @Param("cutoff") Instant cutoff,
            @Param("afterUserId") Integer afterUserId,
            Pageable pageable);
}
