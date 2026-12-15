package com.ecommerce.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.ecommerce.model.Orders;
import com.ecommerce.model.User;

@Repository
public interface OrderRepository extends JpaRepository<Orders, Integer> {

    List<Orders> findByUser(User user);

    @EntityGraph(attributePaths = {"orderItems"})
    List<Orders> findByUserOrderByOrderDateDesc(User user);

    @Override
    @EntityGraph(attributePaths = {"user", "orderItems", "orderItems.product"})
    Optional<Orders> findById(Integer id);

    List<Orders> findByUserId(Integer userId);
}
