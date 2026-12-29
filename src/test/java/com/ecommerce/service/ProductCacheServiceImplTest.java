package com.ecommerce.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.ecommerce.cache.CacheTtlPolicy;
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
import com.ecommerce.exception.BulkheadFullException;
import com.ecommerce.exception.ProductNotFoundException;
import com.ecommerce.service.impl.ProductCacheServiceImpl;
import com.ecommerce.service.impl.ProductReadStore;

@ExtendWith(MockitoExtension.class)
@DisplayName("ProductCacheServiceImpl Unit Tests")
class ProductCacheServiceImplTest {

    @Mock
    private ProductRedisCacheStore cacheStore;

    @Mock
    private ProductReadStore productReadStore;

    private ProductCacheProperties properties;
    private CacheTtlPolicy ttlPolicy;
    private ProductCacheServiceImpl service;
    private ProductMetaCacheDto sampleMeta;

    @BeforeEach
    void setUp() {
        this.properties = new ProductCacheProperties();
        this.properties.setMetaTtlSeconds(600L);
        this.properties.setStockTtlSeconds(60L);
        this.properties.setNegativeTtlSeconds(30L);
        this.properties.setTtlJitterRatio(0.0);
        this.properties.setSingleFlightTimeoutMs(5000L);
        this.ttlPolicy = new CacheTtlPolicy(this.properties, () -> 0.0);
        this.service = new ProductCacheServiceImpl(
                this.cacheStore, this.productReadStore, this.ttlPolicy, this.properties
        );
        this.sampleMeta = new ProductMetaCacheDto(
                1, "MacBook Pro", "M4", 1001, "Apple", "Laptop", 1999.0
        );
    }

    @Test
    @DisplayName("getProductById: Should reject null, 0, and negative IDs with 400 BadRequest before touching Redis or DB")
    void getProductById_NonPositiveId_ThrowsBadRequestWithoutTouchingRedisOrDb() {
        assertThrows(BadRequestException.class, () -> service.getProductById(null));
        assertThrows(BadRequestException.class, () -> service.getProductById(0));
        assertThrows(BadRequestException.class, () -> service.getProductById(-42));

        verifyNoInteractions(cacheStore, productReadStore);
    }

    @Test
    @DisplayName("getProductById: Full HIT should assemble DTO with zero DB queries and skip SingleFlight double-check")
    void getProductById_FullHit_ReturnsDtoWithoutDbAccess() {
        when(cacheStore.getProductPair(1))
                .thenReturn(new ProductCachePair(MetaCacheLookup.hit(sampleMeta), Optional.of(12), true));

        ProductResponseDto result = service.getProductById(1);

        assertEquals(1, result.getId());
        assertEquals("MacBook Pro", result.getName());
        assertEquals(1999.0, result.getPrice());
        assertEquals(12, result.getStock());
        verify(cacheStore, times(1)).getProductPair(1);
        verifyNoInteractions(productReadStore);
    }

    @Test
    @DisplayName("getProductById: Negative HIT should throw 404 ProductNotFoundException with zero DB queries")
    void getProductById_NegativeHit_ThrowsNotFoundWithoutDbAccess() {
        when(cacheStore.getProductPair(999))
                .thenReturn(new ProductCachePair(MetaCacheLookup.negativeHit(), Optional.empty(), true));

        assertThrows(ProductNotFoundException.class, () -> service.getProductById(999));
        verify(cacheStore, times(1)).getProductPair(999);
        verifyNoInteractions(productReadStore);
    }

    @Test
    @DisplayName("getProductById: Stock-only MISS on existing product (including stock=0) should query only stock")
    void getProductById_StockOnlyMiss_LoadsOnlyStockAndPopulatesStockKey() {
        when(cacheStore.getProductPair(1))
                .thenReturn(new ProductCachePair(MetaCacheLookup.hit(sampleMeta), Optional.empty(), true));
        when(productReadStore.findStockIfProductExists(1)).thenReturn(Optional.of(0));

        ProductResponseDto result = service.getProductById(1);

        assertEquals(0, result.getStock());
        assertEquals("MacBook Pro", result.getName());
        verify(productReadStore).findStockIfProductExists(1);
        verify(productReadStore, never()).findProductMetaById(anyInt());
        verify(productReadStore, never()).findProductWithStockById(anyInt());
        verify(cacheStore).putStock(1, 0, 60_000L);
    }

    @Test
    @DisplayName("getProductById: Stock-only MISS when product was deleted should self-heal with negative sentinel and throw 404")
    void getProductById_StockOnlyMissAndDeleted_SelfHealsNegativeCacheAndThrows404() {
        when(cacheStore.getProductPair(1))
                .thenReturn(new ProductCachePair(MetaCacheLookup.hit(sampleMeta), Optional.empty(), true));
        when(productReadStore.findStockIfProductExists(1)).thenReturn(Optional.empty());

        assertThrows(ProductNotFoundException.class, () -> service.getProductById(1));

        verify(cacheStore).putNegativeMeta(1, 30_000L);
        verify(cacheStore, never()).putStock(anyInt(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("getProductById: Meta-only MISS should query only product metadata and keep cached stock")
    void getProductById_MetaOnlyMiss_LoadsOnlyMetaAndKeepsCachedStock() {
        when(cacheStore.getProductPair(1))
                .thenReturn(new ProductCachePair(MetaCacheLookup.miss(), Optional.of(18), true));
        when(productReadStore.findProductMetaById(1)).thenReturn(Optional.of(sampleMeta));

        ProductResponseDto result = service.getProductById(1);

        assertEquals(18, result.getStock());
        assertEquals(1999.0, result.getPrice());
        verify(productReadStore).findProductMetaById(1);
        verify(productReadStore, never()).findStockIfProductExists(anyInt());
        verify(cacheStore).putMeta(1, sampleMeta, 600_000L);
        verify(cacheStore, never()).putStock(anyInt(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("getProductById: Full MISS on nonexistent product should write negative sentinel and throw 404")
    void getProductById_FullMissNotFound_WritesNegativeSentinelAndThrows404() {
        when(cacheStore.getProductPair(888)).thenReturn(ProductCachePair.allMiss());
        when(productReadStore.findProductWithStockById(888)).thenReturn(Optional.empty());

        assertThrows(ProductNotFoundException.class, () -> service.getProductById(888));

        verify(cacheStore).putNegativeMeta(888, 30_000L);
        verify(cacheStore, never()).putMeta(anyInt(), eq(sampleMeta), anyLong());
        verify(cacheStore, never()).putStock(anyInt(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("getProductById: Full MISS on existing product should populate both meta and stock keys")
    void getProductById_FullMissFound_PopulatesBothKeysWithIndependentTtls() {
        when(cacheStore.getProductPair(1)).thenReturn(ProductCachePair.allMiss());
        when(productReadStore.findProductWithStockById(1))
                .thenReturn(Optional.of(new ProductReadStore.LoadedProduct(sampleMeta, 7)));

        ProductResponseDto result = service.getProductById(1);

        assertEquals(7, result.getStock());
        verify(cacheStore).putMeta(1, sampleMeta, 600_000L);
        verify(cacheStore).putStock(1, 7, 60_000L);
    }

    @Test
    @DisplayName("getProductById: Double-check HIT inside Leader should close registration race with zero DB queries")
    void getProductById_DoubleCheckHitInsideLeader_ZeroDbQueries() {
        ProductCachePair warmPair = new ProductCachePair(MetaCacheLookup.hit(sampleMeta), Optional.of(14), true);
        when(cacheStore.getProductPair(1)).thenReturn(ProductCachePair.allMiss(), warmPair);

        ProductResponseDto result = service.getProductById(1);

        assertEquals(14, result.getStock());
        assertEquals("MacBook Pro", result.getName());
        verify(cacheStore, times(2)).getProductPair(1);
        verifyNoInteractions(productReadStore);
    }

    @Test
    @DisplayName("getProductById: When initial MGET fails (redisAvailable=false), Leader skips double-check and skips Redis writes")
    void getProductById_RedisUnavailable_SkipsDoubleCheckAndSkipsWrites() {
        when(cacheStore.getProductPair(1)).thenReturn(ProductCachePair.redisUnavailable());
        when(productReadStore.findProductWithStockById(1))
                .thenReturn(Optional.of(new ProductReadStore.LoadedProduct(sampleMeta, 9)));

        ProductResponseDto result = service.getProductById(1);

        assertEquals(9, result.getStock());
        verify(cacheStore, times(1)).getProductPair(1);
        verify(cacheStore, never()).putMeta(anyInt(), eq(sampleMeta), anyLong());
        verify(cacheStore, never()).putStock(anyInt(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("getProductById: Cross-branch concurrent misses coalesce onto 1 Leader and return distinct DTO instances")
    void getProductById_CrossBranchMisses_CoalesceAndAvoidSharedMutableDto() throws Exception {
        CountDownLatch followerJoined = new CountDownLatch(1);
        ProductCacheServiceImpl coalescingService = new ProductCacheServiceImpl(
                this.cacheStore,
                this.productReadStore,
                this.ttlPolicy,
                new SingleFlightGroup<>(5000L, followerJoined::countDown)
        );
        ProductCachePair stockOnlyMiss = new ProductCachePair(MetaCacheLookup.hit(sampleMeta), Optional.empty(), true);
        when(cacheStore.getProductPair(1))
                .thenReturn(stockOnlyMiss, stockOnlyMiss, ProductCachePair.allMiss());

        CountDownLatch leaderEnteredDb = new CountDownLatch(1);
        CountDownLatch releaseLeader = new CountDownLatch(1);
        when(productReadStore.findStockIfProductExists(1)).thenAnswer(inv -> {
            leaderEnteredDb.countDown();
            assertTrue(releaseLeader.await(5, TimeUnit.SECONDS));
            return Optional.of(11);
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ProductResponseDto> threadA = pool.submit(() -> coalescingService.getProductById(1));
            assertTrue(leaderEnteredDb.await(5, TimeUnit.SECONDS));

            // Thread B sees full MISS while Thread A is in-flight for stock-only miss on product 1
            Future<ProductResponseDto> threadB = pool.submit(() -> coalescingService.getProductById(1));
            assertTrue(followerJoined.await(5, TimeUnit.SECONDS));

            // Release Thread A ONLY after Thread B has joined product:v1:1
            releaseLeader.countDown();

            ProductResponseDto dtoA = threadA.get(5, TimeUnit.SECONDS);
            ProductResponseDto dtoB = threadB.get(5, TimeUnit.SECONDS);

            assertEquals(11, dtoA.getStock());
            assertEquals(11, dtoB.getStock());
            assertNotSame(dtoA, dtoB);

            // Mutating caller A's DTO must NOT affect caller B's DTO
            dtoA.setStock(999);
            assertEquals(11, dtoB.getStock());

            verify(productReadStore, times(1)).findStockIfProductExists(1);
            verify(productReadStore, never()).findProductWithStockById(anyInt());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Targeted invalidations should touch only affected keys and markProductDeleted should set N: sentinel")
    void targetedInvalidations_TouchOnlyAffectedKeys() {
        service.evictOnProductCreated(5);
        verify(cacheStore).evictAll(ProductCacheKeys.productKeys(5));

        service.evictProductMeta(5);
        verify(cacheStore).evictAll(List.of(ProductCacheKeys.metaKey(5)));

        service.evictProductStock(5);
        verify(cacheStore).evictAll(List.of(ProductCacheKeys.stockKey(5)));

        service.evictProductStocks(List.of(5, 6, 5));
        verify(cacheStore).evictAll(List.of(ProductCacheKeys.stockKey(5), ProductCacheKeys.stockKey(6)));

        service.markProductDeleted(5);
        verify(cacheStore).putNegativeMeta(5, 30_000L);
    }

    @Test
    @DisplayName("R2b: SingleFlight followers do NOT consume Bulkhead permits; 1-permit bulkhead still serves coalesced hot product")
    void getProductById_SingleFlightFollowersDoNotConsumeBulkheadPermits() throws Exception {
        CountDownLatch followerJoined = new CountDownLatch(1);
        CountDownLatch leaderInDb = new CountDownLatch(1);
        CountDownLatch releaseLeader = new CountDownLatch(1);

        CatalogDbBulkhead singlePermitBulkhead = new CatalogDbBulkhead(true, 1, 50L);
        ProductCacheServiceImpl boundedService = new ProductCacheServiceImpl(
                this.cacheStore,
                this.productReadStore,
                this.ttlPolicy,
                new SingleFlightGroup<>(5000L, followerJoined::countDown),
                singlePermitBulkhead
        );

        when(cacheStore.getProductPair(1)).thenReturn(ProductCachePair.allMiss());
        when(productReadStore.findProductWithStockById(1)).thenAnswer(inv -> {
            leaderInDb.countDown();
            assertTrue(releaseLeader.await(5, TimeUnit.SECONDS));
            return Optional.of(new ProductReadStore.LoadedProduct(sampleMeta, 15));
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ProductResponseDto> leader = pool.submit(() -> boundedService.getProductById(1));
            assertTrue(leaderInDb.await(5, TimeUnit.SECONDS));
            assertEquals(1, singlePermitBulkhead.getInFlightCount());

            // Follower joins product:v1:1 -> MUST NOT touch the saturated 1-permit bulkhead
            Future<ProductResponseDto> follower = pool.submit(() -> boundedService.getProductById(1));
            assertTrue(followerJoined.await(5, TimeUnit.SECONDS));

            // Meanwhile, a DIFFERENT product ID (2) hits the saturated 1-permit bulkhead and fails fast with 503
            when(cacheStore.getProductPair(2)).thenReturn(ProductCachePair.allMiss());
            assertThrows(BulkheadFullException.class, () -> boundedService.getProductById(2));
            verify(productReadStore, never()).findProductWithStockById(2);

            // Cache HIT on product 3 still works with 0 bulkhead permits even while bulkhead is 100% full
            ProductMetaCacheDto meta3 = new ProductMetaCacheDto(3, "Cached", null, 1003, null, null, 50.0);
            when(cacheStore.getProductPair(3))
                    .thenReturn(new ProductCachePair(MetaCacheLookup.hit(meta3), Optional.of(4), true));
            assertEquals(4, boundedService.getProductById(3).getStock());

            releaseLeader.countDown();
            assertEquals(15, leader.get(5, TimeUnit.SECONDS).getStock());
            assertEquals(15, follower.get(5, TimeUnit.SECONDS).getStock());
            assertEquals(0, singlePermitBulkhead.getInFlightCount());
        } finally {
            pool.shutdownNow();
        }
    }
}
