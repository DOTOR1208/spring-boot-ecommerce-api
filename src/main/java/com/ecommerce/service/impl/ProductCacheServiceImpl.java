package com.ecommerce.service.impl;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.ecommerce.cache.CacheTtlPolicy;
import com.ecommerce.cache.CacheValueEnvelope;
import com.ecommerce.cache.CatalogDbBulkhead;
import com.ecommerce.cache.ProductCacheKeys;
import com.ecommerce.cache.ProductCacheProperties;
import com.ecommerce.cache.ProductMetaCacheDto;
import com.ecommerce.cache.ProductRedisCacheStore;
import com.ecommerce.cache.ProductRedisCacheStore.MetaCacheLookup;
import com.ecommerce.cache.ProductRedisCacheStore.ProductCachePair;
import com.ecommerce.cache.SingleFlightGroup;
import com.ecommerce.dto.response.ProductResponseDto;
import com.ecommerce.exception.BadRequestException;
import com.ecommerce.exception.ProductNotFoundException;
import com.ecommerce.service.ProductCacheService;
import com.ecommerce.service.impl.ProductReadStore.LoadedProduct;

import lombok.extern.slf4j.Slf4j;

/**
 * Explicit Cache-Aside orchestrator for single-product reads and targeted post-commit invalidation.
 *
 * <p>Architectural guarantees:
 * <ul>
 *     <li>No {@code @Transactional} on this service: Redis {@code MGET}/{@code SET}/{@code UNLINK}
 *         never run inside a DB transaction, and cache hits acquire zero HikariCP connections.</li>
 *     <li>Metadata ({@code cache:product:v1:{id}:meta}) and stock ({@code cache:product:v1:{id}:stock})
 *         have independent TTLs and targeted invalidations mirroring the DB split.</li>
 *     <li>In-JVM per-key Singleflight ({@code product:v1:{id}}) coalesces concurrent cache misses
 *         across full/meta/stock branches into a single DB leader, shares an immutable
 *         {@link LoadedProduct} record, and builds a fresh {@link ProductResponseDto} per caller.</li>
 *     <li>Accepted Phase 1 consistency trade-off: concurrent read-miss vs. write-evict can produce
 *         bounded stale repopulation (bounded by jittered TTLs, especially short stock TTL), while
 *         cart/checkout always validate authoritative stock and price directly against MySQL.</li>
 * </ul>
 */
@Slf4j
@Service
public class ProductCacheServiceImpl implements ProductCacheService {

    private final ProductRedisCacheStore cacheStore;
    private final ProductReadStore productReadStore;
    private final CacheTtlPolicy ttlPolicy;
    private final SingleFlightGroup<LoadedProduct> singleFlightGroup;
    private final CatalogDbBulkhead dbBulkhead;

    @Autowired
    public ProductCacheServiceImpl(
            final ProductRedisCacheStore cacheStore,
            final ProductReadStore productReadStore,
            final CacheTtlPolicy ttlPolicy,
            final ProductCacheProperties properties,
            final CatalogDbBulkhead dbBulkhead) {
        this(cacheStore, productReadStore, ttlPolicy,
                new SingleFlightGroup<>(properties.getSingleFlightTimeoutMs()), dbBulkhead);
    }

    public ProductCacheServiceImpl(
            final ProductRedisCacheStore cacheStore,
            final ProductReadStore productReadStore,
            final CacheTtlPolicy ttlPolicy,
            final ProductCacheProperties properties) {
        this(cacheStore, productReadStore, ttlPolicy,
                new SingleFlightGroup<>(properties.getSingleFlightTimeoutMs()),
                new CatalogDbBulkhead(properties));
    }

    public ProductCacheServiceImpl(
            final ProductRedisCacheStore cacheStore,
            final ProductReadStore productReadStore,
            final CacheTtlPolicy ttlPolicy,
            final SingleFlightGroup<LoadedProduct> singleFlightGroup,
            final CatalogDbBulkhead dbBulkhead) {
        this.cacheStore = cacheStore;
        this.productReadStore = productReadStore;
        this.ttlPolicy = ttlPolicy;
        this.singleFlightGroup = singleFlightGroup;
        this.dbBulkhead = dbBulkhead;
    }

    public ProductCacheServiceImpl(
            final ProductRedisCacheStore cacheStore,
            final ProductReadStore productReadStore,
            final CacheTtlPolicy ttlPolicy,
            final SingleFlightGroup<LoadedProduct> singleFlightGroup) {
        this(cacheStore, productReadStore, ttlPolicy, singleFlightGroup,
                new CatalogDbBulkhead(new ProductCacheProperties()));
    }

    @Override
    public ProductResponseDto getProductById(final Integer id) {
        validatePositiveProductId(id);

        ProductCachePair initialPair = this.cacheStore.getProductPair(id);
        MetaCacheLookup initialMeta = initialPair.meta();

        if (initialMeta.status() == CacheValueEnvelope.LookupStatus.NEGATIVE_HIT) {
            throw productNotFound(id);
        }

        if (initialMeta.status() == CacheValueEnvelope.LookupStatus.HIT && initialPair.stock().isPresent()) {
            return initialMeta.value().toResponseDto(initialPair.stock().get());
        }

        boolean canUseRedis = initialPair.redisAvailable();
        String flightKey = ProductCacheKeys.singleFlightKey(id);
        LoadedProduct loaded = this.singleFlightGroup.execute(
                flightKey,
                () -> resolveMissAsLeader(id, canUseRedis)
        );
        // Build a fresh mutable DTO per caller from immutable LoadedProduct (zero shared mutable state)
        return loaded.meta().toResponseDto(loaded.stock());
    }

    @Override
    public void evictOnProductCreated(final Integer productId) {
        if (productId == null || productId <= 0) {
            return;
        }
        this.cacheStore.evictAll(ProductCacheKeys.productKeys(productId));
    }

    @Override
    public void evictProductMeta(final Integer productId) {
        if (productId == null || productId <= 0) {
            return;
        }
        this.cacheStore.evictAll(List.of(ProductCacheKeys.metaKey(productId)));
    }

    @Override
    public void evictProductStock(final Integer productId) {
        if (productId == null || productId <= 0) {
            return;
        }
        this.cacheStore.evictAll(List.of(ProductCacheKeys.stockKey(productId)));
    }

    @Override
    public void evictProductStocks(final Collection<Integer> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return;
        }
        List<String> stockKeys = productIds.stream()
                .filter(id -> id != null && id > 0)
                .distinct()
                .map(ProductCacheKeys::stockKey)
                .toList();
        this.cacheStore.evictAll(stockKeys);
    }

    @Override
    public void markProductDeleted(final Integer productId) {
        if (productId == null || productId <= 0) {
            return;
        }
        this.cacheStore.putNegativeMeta(productId, this.ttlPolicy.negativeTtlMillis());
        this.cacheStore.evictAll(List.of(ProductCacheKeys.stockKey(productId)));
    }

    private LoadedProduct resolveMissAsLeader(final Integer id, final boolean canUseRedis) {
        if (!canUseRedis) {
            // Initial MGET already encountered Redis unavailability/timeout (or CB OPEN): skip
            // double-check and Redis writes while still protecting MySQL via CatalogDbBulkhead.
            return this.dbBulkhead.execute(() -> this.productReadStore.findProductWithStockById(id))
                    .orElseThrow(() -> productNotFound(id));
        }

        // Double-check Redis as Leader to close the registration race when a previous Leader
        // populated cache and exited inFlight right before this caller registered.
        ProductCachePair pair = this.cacheStore.getProductPair(id);
        if (!pair.redisAvailable()) {
            return this.dbBulkhead.execute(() -> this.productReadStore.findProductWithStockById(id))
                    .orElseThrow(() -> productNotFound(id));
        }

        MetaCacheLookup metaLookup = pair.meta();
        if (metaLookup.status() == CacheValueEnvelope.LookupStatus.NEGATIVE_HIT) {
            throw productNotFound(id);
        }
        if (metaLookup.status() == CacheValueEnvelope.LookupStatus.HIT && pair.stock().isPresent()) {
            return new LoadedProduct(metaLookup.value(), pair.stock().get());
        }
        if (metaLookup.status() == CacheValueEnvelope.LookupStatus.HIT) {
            return loadStockOnly(id, metaLookup.value());
        }
        if (pair.stock().isPresent()) {
            return loadMetaOnly(id, pair.stock().get());
        }
        return loadFullProduct(id);
    }

    private LoadedProduct loadStockOnly(final Integer id, final ProductMetaCacheDto cachedMeta) {
        Optional<Integer> stockOpt = this.dbBulkhead.execute(() -> this.productReadStore.findStockIfProductExists(id));
        if (stockOpt.isEmpty()) {
            log.info("Self-healing stale product metadata cache for deleted product ID {}", id);
            this.cacheStore.putNegativeMeta(id, this.ttlPolicy.negativeTtlMillis());
            throw productNotFound(id);
        }
        int stock = stockOpt.get();
        this.cacheStore.putStock(id, stock, this.ttlPolicy.stockTtlMillis());
        return new LoadedProduct(cachedMeta, stock);
    }

    private LoadedProduct loadMetaOnly(final Integer id, final int cachedStock) {
        Optional<ProductMetaCacheDto> metaOpt = this.dbBulkhead.execute(
                () -> this.productReadStore.findProductMetaById(id));
        if (metaOpt.isEmpty()) {
            this.cacheStore.putNegativeMeta(id, this.ttlPolicy.negativeTtlMillis());
            this.cacheStore.evictAll(List.of(ProductCacheKeys.stockKey(id)));
            throw productNotFound(id);
        }
        ProductMetaCacheDto loadedMeta = metaOpt.get();
        this.cacheStore.putMeta(id, loadedMeta, this.ttlPolicy.metaTtlMillis());
        return new LoadedProduct(loadedMeta, cachedStock);
    }

    private LoadedProduct loadFullProduct(final Integer id) {
        Optional<LoadedProduct> loadedOpt = this.dbBulkhead.execute(
                () -> this.productReadStore.findProductWithStockById(id));
        if (loadedOpt.isEmpty()) {
            this.cacheStore.putNegativeMeta(id, this.ttlPolicy.negativeTtlMillis());
            throw productNotFound(id);
        }
        LoadedProduct loaded = loadedOpt.get();
        this.cacheStore.putMeta(id, loaded.meta(), this.ttlPolicy.metaTtlMillis());
        this.cacheStore.putStock(id, loaded.stock(), this.ttlPolicy.stockTtlMillis());
        return loaded;
    }

    private void validatePositiveProductId(final Integer id) {
        if (id == null || id <= 0) {
            throw new BadRequestException("Product ID must be a positive integer");
        }
    }

    private ProductNotFoundException productNotFound(final Integer id) {
        return new ProductNotFoundException(String.format("Product not found with id: %d", id));
    }
}
