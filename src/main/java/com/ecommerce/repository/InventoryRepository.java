package com.ecommerce.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.ecommerce.model.Inventory;

import jakarta.persistence.LockModeType;

@Repository
public interface InventoryRepository extends JpaRepository<Inventory, Integer> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT i FROM Inventory i WHERE i.productId = :productId")
    Optional<Inventory> findByProductIdForUpdate(@Param("productId") Integer productId);

    @Modifying(flushAutomatically = true)
    @Query("UPDATE Inventory i SET i.stock = i.stock - :quantity "
            + "WHERE i.productId = :productId AND i.stock >= :quantity")
    int deductStock(@Param("productId") Integer productId, @Param("quantity") int quantity);

    @Modifying(flushAutomatically = true)
    @Query("UPDATE Inventory i SET i.stock = i.stock + :delta "
            + "WHERE i.productId = :productId "
            + "AND ((:delta > 0 AND i.stock <= :maxStock - :delta) "
            + "OR (:delta < 0 AND i.stock >= -:delta))")
    int adjustStock(@Param("productId") Integer productId,
                    @Param("delta") int delta,
                    @Param("maxStock") int maxStock);
}
