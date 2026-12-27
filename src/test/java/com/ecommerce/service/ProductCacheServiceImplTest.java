package com.ecommerce.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.ecommerce.cache.CacheTtlPolicy;
import com.ecommerce.cache.ProductCacheKeys;
import com.ecommerce.cache.ProductCacheProperties;
import com.ecommerce.cache.ProductMetaCacheDto;
import com.ecommerce.cache.ProductRedisCacheStore;
import com.ecommerce.cache.ProductRedisCacheStore.MetaCacheLookup;
import com.ecommerce.cache.ProductRedisCacheStore.ProductCachePair;
import com.ecommerce.dto.response.ProductResponseDto;
import com.ecommerce.exception.BadRequestException;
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

    private CacheTtlPolicy ttlPolicy;
    private ProductCacheServiceImpl service;
    private ProductMetaCacheDto sampleMeta;

    @BeforeEach
    void setUp() {
        ProductCacheProperties props = new ProductCacheProperties();
        props.setMetaTtlSeconds(600L);
        props.setStockTtlSeconds(60L);
        props.setNegativeTtlSeconds(30L);
        props.setTtlJitterRatio(0.0);
        this.ttlPolicy = new CacheTtlPolicy(props, () -> 0.0);
        this.service = new ProductCacheServiceImpl(this.cacheStore, this.productReadStore, this.ttlPolicy);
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
    @DisplayName("getProductById: Full HIT should assemble DTO with zero DB queries")
    void getProductById_FullHit_ReturnsDtoWithoutDbAccess() {
        when(cacheStore.getProductPair(1))
                .thenReturn(new ProductCachePair(MetaCacheLookup.hit(sampleMeta), Optional.of(12)));

        ProductResponseDto result = service.getProductById(1);

        assertEquals(1, result.getId());
        assertEquals("MacBook Pro", result.getName());
        assertEquals(1999.0, result.getPrice());
        assertEquals(12, result.getStock());
        verifyNoInteractions(productReadStore);
    }

    @Test
    @DisplayName("getProductById: Negative HIT should throw 404 ProductNotFoundException with zero DB queries")
    void getProductById_NegativeHit_ThrowsNotFoundWithoutDbAccess() {
        when(cacheStore.getProductPair(999))
                .thenReturn(new ProductCachePair(MetaCacheLookup.negativeHit(), Optional.empty()));

        assertThrows(ProductNotFoundException.class, () -> service.getProductById(999));
        verifyNoInteractions(productReadStore);
    }

    @Test
    @DisplayName("getProductById: Stock-only MISS on existing product (including stock=0) should query only stock")
    void getProductById_StockOnlyMiss_LoadsOnlyStockAndPopulatesStockKey() {
        when(cacheStore.getProductPair(1))
                .thenReturn(new ProductCachePair(MetaCacheLookup.hit(sampleMeta), Optional.empty()));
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
                .thenReturn(new ProductCachePair(MetaCacheLookup.hit(sampleMeta), Optional.empty()));
        when(productReadStore.findStockIfProductExists(1)).thenReturn(Optional.empty());

        assertThrows(ProductNotFoundException.class, () -> service.getProductById(1));

        verify(cacheStore).putNegativeMeta(1, 30_000L);
        verify(cacheStore, never()).putStock(anyInt(), anyInt(), anyLong());
    }

    @Test
    @DisplayName("getProductById: Meta-only MISS should query only product metadata and keep cached stock")
    void getProductById_MetaOnlyMiss_LoadsOnlyMetaAndKeepsCachedStock() {
        when(cacheStore.getProductPair(1))
                .thenReturn(new ProductCachePair(MetaCacheLookup.miss(), Optional.of(18)));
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
}
