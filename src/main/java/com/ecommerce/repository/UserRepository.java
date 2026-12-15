package com.ecommerce.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.ecommerce.model.User;

@Repository
public interface UserRepository extends JpaRepository<User, Integer> {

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
}
