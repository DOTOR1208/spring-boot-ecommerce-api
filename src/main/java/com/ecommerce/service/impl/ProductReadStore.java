package com.ecommerce.service.impl;

import java.util.Optional;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.ecommerce.cache.ProductMetaCacheDto;
import com.ecommerce.model.Inventory;
import com.ecommerce.model.Product;
import com.ecommerce.repository.InventoryRepository;
import com.ecommerce.repository.ProductRepository;

import lombok.RequiredArgsConstructor;

/**
 * Isolated read-only transactional DB loader for product cache misses.
 *
 * <p>Kept as a dedicated Spring bean so {@link ProductCacheServiceImpl} runs Redis operations
 * outside any database transaction boundary, ensuring cache hits open zero DB transactions and
 * acquire zero HikariCP connections.
 */
@Component
@RequiredArgsConstructor
public class ProductReadStore {

    private static final int READ_TX_TIMEOUT_SECONDS = 4;

    private final ProductRepository productRepository;
    private final InventoryRepository inventoryRepository;

    public record LoadedProduct(ProductMetaCacheDto meta, int stock) {
    }

    @Transactional(readOnly = true, timeout = READ_TX_TIMEOUT_SECONDS)
    public Optional<LoadedProduct> findProductWithStockById(final Integer id) {
        Optional<Product> productOpt = this.productRepository.findById(id);
        if (productOpt.isEmpty()) {
            return Optional.empty();
        }
        int stock = this.inventoryRepository.findById(id)
                .map(Inventory::getStock)
                .orElse(0);
        return Optional.of(new LoadedProduct(ProductMetaCacheDto.fromEntity(productOpt.get()), stock));
    }

    @Transactional(readOnly = true, timeout = READ_TX_TIMEOUT_SECONDS)
    public Optional<ProductMetaCacheDto> findProductMetaById(final Integer id) {
        return this.productRepository.findById(id)
                .map(ProductMetaCacheDto::fromEntity);
    }

    /**
     * Loads inventory stock for a product whose metadata was already served from cache.
     *
     * <p>On normal existing products (including {@code stock = 0}), the {@code inventories} row exists
     * and only 1 PK query runs. Only if the inventory row is absent (e.g., concurrent deletion whose
     * cache invalidation was delayed or lost) does this check {@code productRepository.existsById(id)}
     * so callers can self-heal with a negative cache entry instead of caching a phantom {@code stock = 0}.
     */
    @Transactional(readOnly = true, timeout = READ_TX_TIMEOUT_SECONDS)
    public Optional<Integer> findStockIfProductExists(final Integer id) {
        Optional<Inventory> inventoryOpt = this.inventoryRepository.findById(id);
        if (inventoryOpt.isPresent()) {
            return Optional.of(inventoryOpt.get().getStock());
        }
        if (!this.productRepository.existsById(id)) {
            return Optional.empty();
        }
        return Optional.of(0);
    }
}
