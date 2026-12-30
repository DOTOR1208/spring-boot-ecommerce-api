package com.ecommerce.service;

import java.util.Collection;

import com.ecommerce.cache.CacheEvictionResult;
import com.ecommerce.dto.response.ProductResponseDto;

/**
 * Explicit Cache-Aside service for product reads and targeted post-commit cache invalidations.
 */
public interface ProductCacheService {

    ProductResponseDto getProductById(Integer id);

    void evictOnProductCreated(Integer productId);

    void evictProductMeta(Integer productId);

    void evictProductStock(Integer productId);

    void evictProductStocks(Collection<Integer> productIds);

    void markProductDeleted(Integer productId);

    CacheEvictionResult evictProductByAdmin(Integer productId);

    int getSingleFlightInFlightCount();
}
