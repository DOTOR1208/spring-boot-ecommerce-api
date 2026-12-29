package com.ecommerce.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.ecommerce.cache.CacheCircuitBreaker;
import com.ecommerce.cache.CacheCircuitBreaker.State;
import com.ecommerce.cache.CacheEvictionResult;
import com.ecommerce.cache.CacheTtlPolicy;
import com.ecommerce.cache.CatalogDbBulkhead;
import com.ecommerce.cache.ProductCacheKeys;
import com.ecommerce.cache.ProductCacheProperties;
import com.ecommerce.cache.ProductRedisCacheStore;
import com.ecommerce.cache.SingleFlightGroup;
import com.ecommerce.dto.request.CartRequestDto;
import com.ecommerce.dto.request.ProductRequestDto;
import com.ecommerce.dto.response.ProductResponseDto;
import com.ecommerce.exception.BulkheadFullException;
import com.ecommerce.service.ProductCacheService;
import com.ecommerce.service.impl.ProductCacheServiceImpl;
import com.ecommerce.service.impl.ProductReadStore;
import com.fasterxml.jackson.databind.JsonNode;

@DisplayName("Phase 2A Cache Resilience Integration Tests (Circuit Breaker & Bulkhead on MySQL 8 + Dual Redis 7)")
class ProductCacheResilienceIntegrationTest extends BaseIntegrationTest {

    @Autowired
    @Qualifier("stringRedisTemplate")
    private StringRedisTemplate cacheRedisTemplate;

    @Autowired
    private ProductReadStore productReadStore;

    @Autowired
    private CacheTtlPolicy cacheTtlPolicy;

    @Test
    @DisplayName("R1/R3: CircuitBreaker trips after transport failures, short-circuits 0ms to real MySQL, and recovers via HALF_OPEN probe")
    void r1_r3_circuitBreakerTripsShortCircuitsAndRecoversOnRealRedis() {
        String adminToken = createAdminAndGetToken("admin_resilience_r1");
        Integer productId = createProductViaApi(adminToken, "Resilience Router", 96001, 14, 129.0);
        cacheRedisTemplate.delete(ProductCacheKeys.productKeys(productId));

        ProductCacheProperties props = new ProductCacheProperties();
        props.setCircuitBreakerEnabled(true);
        props.setCircuitBreakerFailureThreshold(3);
        props.setCircuitBreakerOpenDurationMs(15_000L);
        props.setCircuitBreakerOpenJitterMs(2_000L);

        TestMutableClock clock = new TestMutableClock(200_000L);
        CacheCircuitBreaker cb = new CacheCircuitBreaker(props, clock, () -> 2_000L);

        // Switchable template: simulates Redis outage, then restores to real Redis 7 container
        AtomicBoolean redisHealthy = new AtomicBoolean(false);
        StringRedisTemplate switchableTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> switchableOps = mock(ValueOperations.class);
        when(switchableTemplate.opsForValue()).thenReturn(switchableOps);
        when(switchableOps.multiGet(any())).thenAnswer(inv -> {
            if (!redisHealthy.get()) {
                throw new RedisConnectionFailureException("Simulated Redis blackout");
            }
            @SuppressWarnings("unchecked")
            List<String> keys = (List<String>) inv.getArgument(0);
            return cacheRedisTemplate.opsForValue().multiGet(keys);
        });
        when(switchableTemplate.unlink(anyCollection())).thenAnswer(inv -> {
            if (!redisHealthy.get()) {
                throw new RedisConnectionFailureException("Simulated Redis blackout");
            }
            @SuppressWarnings("unchecked")
            List<String> keys = (List<String>) inv.getArgument(0);
            return cacheRedisTemplate.unlink(keys);
        });
        org.mockito.Mockito.doAnswer(inv -> {
            if (!redisHealthy.get()) {
                throw new RedisConnectionFailureException("Simulated Redis blackout");
            }
            cacheRedisTemplate.opsForValue().set(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
            return null;
        }).when(switchableOps).set(any(), any(), any(java.time.Duration.class));

        ProductRedisCacheStore store = new ProductRedisCacheStore(switchableTemplate, objectMapper, props, cb);
        ProductCacheService service = new ProductCacheServiceImpl(
                store, productReadStore, cacheTtlPolicy, props, new CatalogDbBulkhead(props)
        );

        // 1. Three failures while CLOSED trip breaker -> OPEN (all 3 still succeed fail-open from MySQL!)
        for (int i = 0; i < 3; i++) {
            ProductResponseDto dto = service.getProductById(productId);
            assertThat(dto.getName()).isEqualTo("Resilience Router");
            assertThat(dto.getStock()).isEqualTo(14);
        }
        assertThat(cb.getState()).isEqualTo(State.OPEN);

        // 2. While OPEN, subsequent reads and evicts short-circuit with ZERO Redis calls
        ProductResponseDto bypassedDto = service.getProductById(productId);
        assertThat(bypassedDto.getPrice()).isEqualTo(129.0);
        CacheEvictionResult skippedEvict = store.evictAll(ProductCacheKeys.productKeys(productId));
        assertThat(skippedEvict).isEqualTo(CacheEvictionResult.SKIPPED_CIRCUIT_BREAKER);
        verify(switchableOps, times(3)).multiGet(any());

        // 3. Redis recovers and openDuration + jitter elapses -> single HALF_OPEN probe closes breaker
        redisHealthy.set(true);
        clock.advanceMillis(17_000L);

        ProductResponseDto recoveredDto = service.getProductById(productId);
        assertThat(recoveredDto.getStock()).isEqualTo(14);
        assertThat(cb.getState()).isEqualTo(State.CLOSED);
        assertThat(cb.getConsecutiveFailures()).isZero();
        assertThat(cacheRedisTemplate.opsForValue().get(ProductCacheKeys.metaKey(productId)))
                .contains("Resilience Router");
        assertThat(cacheRedisTemplate.opsForValue().get(ProductCacheKeys.stockKey(productId)))
                .isEqualTo("V:14");
    }

    @Test
    @DisplayName("R2/R4: Bulkhead + SingleFlight synergy serves 15 coalesced hot requests on 1 permit, sheds distinct-key overflow with 503, and preserves checkout headroom")
    void r2_r4_bulkheadSingleFlightSynergy_AndCheckoutHeadroomUnderSaturation() throws Exception {
        String adminToken = createAdminAndGetToken("admin_resilience_r2");
        Integer product1 = createProductViaApi(adminToken, "Hot Synergy Item", 96002, 10, 50.0);
        Integer product2 = createProductViaApi(adminToken, "Overflow Item B", 96003, 10, 60.0);
        Integer product3 = createProductViaApi(adminToken, "Checkout Headroom Item", 96004, 10, 70.0);
        cacheRedisTemplate.delete(ProductCacheKeys.productKeys(product1));
        cacheRedisTemplate.delete(ProductCacheKeys.productKeys(product2));
        cacheRedisTemplate.delete(ProductCacheKeys.productKeys(product3));

        // Part A: 1-permit bulkhead + SingleFlight serves 15 concurrent requests for the SAME cold product
        ProductCacheProperties props = new ProductCacheProperties();
        CacheCircuitBreaker cb = new CacheCircuitBreaker(props);
        ProductRedisCacheStore store = new ProductRedisCacheStore(cacheRedisTemplate, objectMapper, props, cb);
        CatalogDbBulkhead singlePermitBulkhead = new CatalogDbBulkhead(true, 1, 200L);
        ProductCacheServiceImpl synergyService = new ProductCacheServiceImpl(
                store, productReadStore, cacheTtlPolicy, new SingleFlightGroup<>(5000L), singlePermitBulkhead
        );

        int threads = 15;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<ProductResponseDto>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return synergyService.getProductById(product1);
                }));
            }
            for (Future<ProductResponseDto> f : futures) {
                ProductResponseDto dto = f.get(10, TimeUnit.SECONDS);
                assertThat(dto.getName()).isEqualTo("Hot Synergy Item");
                assertThat(dto.getStock()).isEqualTo(10);
            }
            assertThat(singlePermitBulkhead.getInFlightCount()).isZero();
        } finally {
            pool.shutdownNow();
        }

        // Part B: Saturate a 2-permit catalog bulkhead -> 3rd distinct cold product sheds load with BulkheadFullException,
        // while a real Checkout HTTP transaction still completes 200 OK using remaining HikariCP capacity headroom
        CatalogDbBulkhead twoPermitBulkhead = new CatalogDbBulkhead(true, 2, 100L);
        ProductCacheServiceImpl boundedService = new ProductCacheServiceImpl(
                store, productReadStore, cacheTtlPolicy, new SingleFlightGroup<>(5000L), twoPermitBulkhead
        );

        String userToken = createUserAndGetToken("user_resilience_r4");
        HttpHeaders userHeaders = createAuthHeaders(userToken);
        restTemplate.postForEntity(
                "/api/cart/items",
                new HttpEntity<>(CartRequestDto.builder().productId(product3).quantity(2).build(), userHeaders),
                JsonNode.class
        );

        CountDownLatch twoPermitsHeld = new CountDownLatch(2);
        CountDownLatch releaseHolders = new CountDownLatch(1);
        ExecutorService holderPool = Executors.newFixedThreadPool(2);
        try {
            Future<String> h1 = holderPool.submit(() -> twoPermitBulkhead.execute(() -> {
                twoPermitsHeld.countDown();
                awaitLatch(releaseHolders);
                return "held-1";
            }));
            Future<String> h2 = holderPool.submit(() -> twoPermitBulkhead.execute(() -> {
                twoPermitsHeld.countDown();
                awaitLatch(releaseHolders);
                return "held-2";
            }));
            assertThat(twoPermitsHeld.await(5, TimeUnit.SECONDS)).isTrue();

            // Distinct cold product 2 hits saturated catalog bulkhead -> fast 503 BulkheadFullException
            assertThatThrownBy(() -> boundedService.getProductById(product2))
                    .isInstanceOf(BulkheadFullException.class);

            // Real Checkout HTTP transaction proceeds unaffected with 200 OK
            ResponseEntity<JsonNode> checkoutRes = restTemplate.postForEntity(
                    "/api/orders/checkout",
                    new HttpEntity<>(userHeaders),
                    JsonNode.class
            );
            assertThat(checkoutRes.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(inventoryRepository.findById(product3).orElseThrow().getStock()).isEqualTo(8);

            releaseHolders.countDown();
            assertThat(h1.get(5, TimeUnit.SECONDS)).isEqualTo("held-1");
            assertThat(h2.get(5, TimeUnit.SECONDS)).isEqualTo("held-2");
            assertThat(twoPermitBulkhead.getAvailablePermits()).isEqualTo(2);
        } finally {
            holderPool.shutdownNow();
        }
    }

    private Integer createProductViaApi(
            final String adminToken,
            final String name,
            final int itemCode,
            final int stock,
            final double price) {
        ProductRequestDto req = ProductRequestDto.builder()
                .name(name)
                .itemCode(itemCode)
                .stock(stock)
                .price(price)
                .build();
        ResponseEntity<JsonNode> res = restTemplate.postForEntity(
                "/api/products",
                new HttpEntity<>(req, createAuthHeaders(adminToken)),
                JsonNode.class
        );
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        return res.getBody().get("data").get("id").asInt();
    }

    private void awaitLatch(final CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(ex);
        }
    }

    private static final class TestMutableClock extends Clock {
        private final AtomicLong currentMillis;

        private TestMutableClock(final long initialMillis) {
            this.currentMillis = new AtomicLong(initialMillis);
        }

        void advanceMillis(final long deltaMillis) {
            this.currentMillis.addAndGet(deltaMillis);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(this.currentMillis.get());
        }

        @Override
        public long millis() {
            return this.currentMillis.get();
        }
    }
}
