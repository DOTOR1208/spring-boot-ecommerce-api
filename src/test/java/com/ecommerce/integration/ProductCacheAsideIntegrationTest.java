package com.ecommerce.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.ecommerce.cache.CacheTtlPolicy;
import com.ecommerce.cache.CacheValueEnvelope;
import com.ecommerce.cache.ProductCacheKeys;
import com.ecommerce.cache.ProductCacheProperties;
import com.ecommerce.cache.ProductMetaCacheDto;
import com.ecommerce.cache.ProductRedisCacheStore;
import com.ecommerce.dto.request.AdjustStockRequest;
import com.ecommerce.dto.request.CartRequestDto;
import com.ecommerce.dto.request.ProductRequestDto;
import com.ecommerce.dto.response.ProductResponseDto;
import com.ecommerce.model.Orders;
import com.ecommerce.repository.OrderRepository;
import com.ecommerce.service.ProductCacheService;
import com.ecommerce.service.ProductService;
import com.ecommerce.service.impl.ProductCacheServiceImpl;
import com.ecommerce.service.impl.ProductReadStore;
import com.fasterxml.jackson.databind.JsonNode;

import jakarta.persistence.EntityManagerFactory;

@DisplayName("Phase 1 Product Cache-Aside Core Integration Tests (MySQL 8 + Dual Redis 7)")
class ProductCacheAsideIntegrationTest extends BaseIntegrationTest {

    @Autowired
    @Qualifier("stringRedisTemplate")
    private StringRedisTemplate cacheRedisTemplate;

    @Autowired
    private ProductService productService;

    @Autowired
    private ProductCacheService productCacheService;

    @Autowired
    private ProductReadStore productReadStore;

    @Autowired
    private CacheTtlPolicy cacheTtlPolicy;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Test
    @DisplayName("T1/T8/T9/T10: Split meta/stock MGET with typed JSON, jittered TTL, and zero DB connection on Cache HIT")
    void splitMetaStock_MgetTypedJsonJitteredTtl_ZeroDbConnectionOnCacheHit() {
        String adminToken = createAdminAndGetToken("admin_cache_core_t1");
        Integer productId = createProductViaApi(adminToken, "Core Cache Laptop", 95001, 15, 250.0);

        String metaKey = ProductCacheKeys.metaKey(productId);
        String stockKey = ProductCacheKeys.stockKey(productId);
        assertThat(metaKey).isEqualTo("cache:product:v1:{" + productId + "}:meta");
        assertThat(stockKey).isEqualTo("cache:product:v1:{" + productId + "}:stock");

        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        try {
            // 1. Cold Cache MISS -> populates meta and stock from MySQL
            stats.clear();
            ResponseEntity<JsonNode> firstGet = restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
            assertThat(firstGet.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(firstGet.getBody().get("data").get("price").asDouble()).isEqualTo(250.0);
            assertThat(firstGet.getBody().get("data").get("stock").asInt()).isEqualTo(15);
            assertThat(stats.getConnectCount()).isPositive();

            String rawMeta = cacheRedisTemplate.opsForValue().get(metaKey);
            String rawStock = cacheRedisTemplate.opsForValue().get(stockKey);
            assertThat(rawMeta).isNotNull().startsWith("V:").contains("250.0").doesNotContain("@class");
            assertThat(rawStock).isEqualTo("V:15");

            Long metaTtlMs = cacheRedisTemplate.getExpire(metaKey, TimeUnit.MILLISECONDS);
            Long stockTtlMs = cacheRedisTemplate.getExpire(stockKey, TimeUnit.MILLISECONDS);
            assertThat(metaTtlMs).isBetween(470_000L, 725_000L);
            assertThat(stockTtlMs).isBetween(40_000L, 75_000L);

            // 2. Warm Cache HIT -> ZERO Hibernate sessions, ZERO DB connections, ZERO SQL statements
            stats.clear();
            ResponseEntity<JsonNode> secondGet = restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
            assertThat(secondGet.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(secondGet.getBody().get("data").get("price").asDouble()).isEqualTo(250.0);
            assertThat(secondGet.getBody().get("data").get("stock").asInt()).isEqualTo(15);
            assertThat(stats.getSessionOpenCount()).isZero();
            assertThat(stats.getConnectCount()).isZero();
            assertThat(stats.getTransactionCount()).isZero();
            assertThat(stats.getPrepareStatementCount()).isZero();
        } finally {
            stats.setStatisticsEnabled(false);
        }
    }

    @Test
    @DisplayName("T2: Fail-open when Cache Redis is unreachable falls back cleanly to real MySQL")
    void redisUnavailable_FailOpenFallbackToRealMySQL() {
        String adminToken = createAdminAndGetToken("admin_cache_core_t2");
        Integer productId = createProductViaApi(adminToken, "FailOpen Speaker", 95002, 9, 89.0);

        StringRedisTemplate brokenTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> brokenOps = mock(ValueOperations.class);
        when(brokenTemplate.opsForValue()).thenReturn(brokenOps);
        when(brokenOps.multiGet(any())).thenThrow(new RedisConnectionFailureException("Simulated Redis outage"));
        doThrow(new RedisConnectionFailureException("Simulated Redis outage"))
                .when(brokenOps).set(any(), any(), any(Duration.class));
        doThrow(new RedisConnectionFailureException("Simulated Redis outage"))
                .when(brokenTemplate).unlink(anyCollection());

        ProductCacheProperties props = new ProductCacheProperties();
        ProductRedisCacheStore brokenStore = new ProductRedisCacheStore(
                brokenTemplate, objectMapper, props
        );
        ProductCacheService failOpenService = new ProductCacheServiceImpl(
                brokenStore, productReadStore, cacheTtlPolicy, props
        );

        ProductResponseDto dto = failOpenService.getProductById(productId);
        assertThat(dto.getId()).isEqualTo(productId);
        assertThat(dto.getName()).isEqualTo("FailOpen Speaker");
        assertThat(dto.getStock()).isEqualTo(9);
        assertThat(dto.getPrice()).isEqualTo(89.0);

        failOpenService.evictProductMeta(productId);
        failOpenService.evictProductStocks(List.of(productId));
        failOpenService.markProductDeleted(productId);
    }

    @Test
    @DisplayName("T3: Non-positive IDs return 400 with 0 Redis/DB calls; nonexistent & deleted products use negative cache; create clears sentinel")
    void idValidation_NegativeCaching_DeleteProactiveSentinel_AndCreateEviction() {
        String adminToken = createAdminAndGetToken("admin_cache_core_t3");
        HttpHeaders adminHeaders = createAuthHeaders(adminToken);

        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        try {
            // 1. id <= 0 -> 400 Bad Request, 0 Redis keys, 0 DB connections
            stats.clear();
            ResponseEntity<JsonNode> zeroRes = restTemplate.getForEntity("/api/products/0", JsonNode.class);
            ResponseEntity<JsonNode> negRes = restTemplate.getForEntity("/api/products/-5", JsonNode.class);
            assertThat(zeroRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(negRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(cacheRedisTemplate.opsForValue().get(ProductCacheKeys.metaKey(0))).isNull();
            assertThat(cacheRedisTemplate.opsForValue().get(ProductCacheKeys.metaKey(-5))).isNull();
            assertThat(stats.getConnectCount()).isZero();

            // 2. Nonexistent positive ID -> 404 + writes negative sentinel "N:" (24..36s)
            int missingId = 999_991;
            cacheRedisTemplate.delete(ProductCacheKeys.productKeys(missingId));
            ResponseEntity<JsonNode> firstMissing = restTemplate.getForEntity("/api/products/" + missingId, JsonNode.class);
            assertThat(firstMissing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            String negativeMetaKey = ProductCacheKeys.metaKey(missingId);
            assertThat(cacheRedisTemplate.opsForValue().get(negativeMetaKey))
                    .isEqualTo(CacheValueEnvelope.NEGATIVE_SENTINEL);
            Long negTtlMs = cacheRedisTemplate.getExpire(negativeMetaKey, TimeUnit.MILLISECONDS);
            assertThat(negTtlMs).isBetween(15_000L, 38_000L);

            // Second GET on nonexistent ID -> 404 served from negative cache with 0 DB connections
            stats.clear();
            ResponseEntity<JsonNode> secondMissing = restTemplate.getForEntity("/api/products/" + missingId, JsonNode.class);
            assertThat(secondMissing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(stats.getConnectCount()).isZero();

            // 3. Delete product -> proactively caches "N:" on meta and unlinks stock
            Integer deletableId = createProductViaApi(adminToken, "Temporary Promo Item", 95003, 5, 40.0);
            restTemplate.getForEntity("/api/products/" + deletableId, JsonNode.class);
            assertThat(cacheRedisTemplate.opsForValue().get(ProductCacheKeys.stockKey(deletableId))).isEqualTo("V:5");

            ResponseEntity<JsonNode> delRes = restTemplate.exchange(
                    "/api/products/" + deletableId,
                    HttpMethod.DELETE,
                    new HttpEntity<>(adminHeaders),
                    JsonNode.class
            );
            assertThat(delRes.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(cacheRedisTemplate.opsForValue().get(ProductCacheKeys.metaKey(deletableId)))
                    .isEqualTo(CacheValueEnvelope.NEGATIVE_SENTINEL);
            assertThat(cacheRedisTemplate.opsForValue().get(ProductCacheKeys.stockKey(deletableId))).isNull();

            // Subsequent GET hits proactive negative sentinel with 0 DB connections
            stats.clear();
            ResponseEntity<JsonNode> afterDeleteGet = restTemplate.getForEntity("/api/products/" + deletableId, JsonNode.class);
            assertThat(afterDeleteGet.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(stats.getConnectCount()).isZero();

            // 4. Create eviction clears any pre-seeded negative sentinel on the product ID
            Integer newlyCreatedId = createProductViaApi(adminToken, "Fresh Launch Item", 95004, 12, 75.0);
            cacheRedisTemplate.opsForValue().set(
                    ProductCacheKeys.metaKey(newlyCreatedId),
                    CacheValueEnvelope.NEGATIVE_SENTINEL,
                    Duration.ofSeconds(30)
            );
            productCacheService.evictOnProductCreated(newlyCreatedId);
            assertThat(cacheRedisTemplate.opsForValue().get(ProductCacheKeys.metaKey(newlyCreatedId))).isNull();
            ResponseEntity<JsonNode> createdGet = restTemplate.getForEntity("/api/products/" + newlyCreatedId, JsonNode.class);
            assertThat(createdGet.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(createdGet.getBody().get("data").get("name").asText()).isEqualTo("Fresh Launch Item");
        } finally {
            stats.setStatisticsEnabled(false);
        }
    }

    @Test
    @DisplayName("T4/T5: Targeted invalidation separates meta vs stock across restock, deduct, update, checkout, and rollback")
    void targetedInvalidation_SeparatesMetaAndStockAndRespectsRollback() {
        String adminToken = createAdminAndGetToken("admin_cache_core_t5");
        HttpHeaders adminHeaders = createAuthHeaders(adminToken);
        Integer productId = createProductViaApi(adminToken, "Targeted Separation Monitor", 95005, 20, 300.0);

        String metaKey = ProductCacheKeys.metaKey(productId);
        String stockKey = ProductCacheKeys.stockKey(productId);

        // Warm both keys
        restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
        String initialMeta = cacheRedisTemplate.opsForValue().get(metaKey);
        assertThat(initialMeta).contains("300.0");
        assertThat(cacheRedisTemplate.opsForValue().get(stockKey)).isEqualTo("V:20");

        // Rollback adjustStock -> neither key evicted
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        txTemplate.executeWithoutResult(status -> {
            productService.adjustStock(productId, AdjustStockRequest.builder().delta(5).build());
            status.setRollbackOnly();
        });
        assertThat(cacheRedisTemplate.opsForValue().get(metaKey)).isEqualTo(initialMeta);
        assertThat(cacheRedisTemplate.opsForValue().get(stockKey)).isEqualTo("V:20");

        // Commit restock (+5) -> ONLY stock key evicted, meta remains warm
        ResponseEntity<JsonNode> restockRes = restTemplate.exchange(
                "/api/products/" + productId + "/stock",
                HttpMethod.PATCH,
                new HttpEntity<>(AdjustStockRequest.builder().delta(5).build(), adminHeaders),
                JsonNode.class
        );
        assertThat(restockRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(cacheRedisTemplate.opsForValue().get(stockKey)).isNull();
        assertThat(cacheRedisTemplate.opsForValue().get(metaKey)).isEqualTo(initialMeta);

        ResponseEntity<JsonNode> afterRestockGet = restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
        assertThat(afterRestockGet.getBody().get("data").get("stock").asInt()).isEqualTo(25);
        assertThat(cacheRedisTemplate.opsForValue().get(stockKey)).isEqualTo("V:25");

        // Commit manual stock deduct (-3) -> ONLY stock key evicted, meta remains warm
        restTemplate.exchange(
                "/api/products/" + productId + "/stock",
                HttpMethod.PATCH,
                new HttpEntity<>(AdjustStockRequest.builder().delta(-3).build(), adminHeaders),
                JsonNode.class
        );
        assertThat(cacheRedisTemplate.opsForValue().get(stockKey)).isNull();
        assertThat(cacheRedisTemplate.opsForValue().get(metaKey)).isEqualTo(initialMeta);
        restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
        assertThat(cacheRedisTemplate.opsForValue().get(stockKey)).isEqualTo("V:22");

        // Commit metadata update (PUT) -> ONLY meta key evicted, stock remains warm
        ProductRequestDto updateReq = ProductRequestDto.builder()
                .name("Targeted Separation Monitor Pro")
                .itemCode(95005)
                .stock(22)
                .price(350.0)
                .build();
        restTemplate.exchange(
                "/api/products/" + productId,
                HttpMethod.PUT,
                new HttpEntity<>(updateReq, adminHeaders),
                JsonNode.class
        );
        assertThat(cacheRedisTemplate.opsForValue().get(metaKey)).isNull();
        assertThat(cacheRedisTemplate.opsForValue().get(stockKey)).isEqualTo("V:22");

        ResponseEntity<JsonNode> afterUpdateGet = restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
        assertThat(afterUpdateGet.getBody().get("data").get("price").asDouble()).isEqualTo(350.0);
        String updatedMeta = cacheRedisTemplate.opsForValue().get(metaKey);
        assertThat(updatedMeta).contains("350.0");

        // Commit checkout (qty=2) -> ONLY stock key evicted, meta remains warm
        String userToken = createUserAndGetToken("user_cache_core_t5");
        HttpHeaders userHeaders = createAuthHeaders(userToken);
        restTemplate.postForEntity(
                "/api/cart/items",
                new HttpEntity<>(CartRequestDto.builder().productId(productId).quantity(2).build(), userHeaders),
                JsonNode.class
        );
        ResponseEntity<JsonNode> checkoutRes = restTemplate.postForEntity(
                "/api/orders/checkout",
                new HttpEntity<>(userHeaders),
                JsonNode.class
        );
        assertThat(checkoutRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(cacheRedisTemplate.opsForValue().get(stockKey)).isNull();
        assertThat(cacheRedisTemplate.opsForValue().get(metaKey)).isEqualTo(updatedMeta);

        ResponseEntity<JsonNode> afterCheckoutGet = restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
        assertThat(afterCheckoutGet.getBody().get("data").get("stock").asInt()).isEqualTo(20);
    }

    @Test
    @DisplayName("T6: Partial-hit (stale meta HIT + stock MISS) self-heals to negative sentinel when product was deleted in DB")
    void partialHit_WhenProductDeletedInDb_SelfHealsWithNegativeSentinel() {
        String adminToken = createAdminAndGetToken("admin_cache_core_t6");
        Integer productId = createProductViaApi(adminToken, "Ghost Product SelfHeal", 95006, 4, 60.0);

        String metaKey = ProductCacheKeys.metaKey(productId);
        String stockKey = ProductCacheKeys.stockKey(productId);

        // Warm both keys
        restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
        assertThat(cacheRedisTemplate.opsForValue().get(metaKey)).contains("Ghost Product SelfHeal");

        // Simulate lost delete invalidation: delete rows directly in MySQL and expire only stock key in Redis
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        txTemplate.executeWithoutResult(status -> {
            inventoryRepository.deleteById(productId);
            inventoryRepository.flush();
            productRepository.deleteById(productId);
            productRepository.flush();
        });
        cacheRedisTemplate.delete(stockKey);

        // First GET discovers deletion, returns 404, and self-heals meta key to "N:"
        ResponseEntity<JsonNode> firstGet = restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
        assertThat(firstGet.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(cacheRedisTemplate.opsForValue().get(metaKey)).isEqualTo(CacheValueEnvelope.NEGATIVE_SENTINEL);
        assertThat(cacheRedisTemplate.opsForValue().get(stockKey)).isNull();

        // Second GET is served directly from self-healed negative cache with 0 DB connections
        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        try {
            stats.clear();
            ResponseEntity<JsonNode> secondGet = restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
            assertThat(secondGet.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(stats.getConnectCount()).isZero();
        } finally {
            stats.setStatisticsEnabled(false);
        }
    }

    @Test
    @DisplayName("T7/T9: Checkout ignores poisoned Redis stock/price; corrupted Redis payloads degrade cleanly to MySQL")
    void checkoutIndependentOfPoisonedCache_AndCorruptedPayloadDegradesToMySQL() throws Exception {
        String adminToken = createAdminAndGetToken("admin_cache_core_t7");
        Integer productId = createProductViaApi(adminToken, "Authoritative Price Headset", 95007, 5, 100.0);

        String metaKey = ProductCacheKeys.metaKey(productId);
        String stockKey = ProductCacheKeys.stockKey(productId);

        // Poison Redis with fake stock=999 and fake price=1.0
        ProductMetaCacheDto poisonedMeta = new ProductMetaCacheDto(
                productId, "Authoritative Price Headset", null, 95007, null, null, 1.0
        );
        cacheRedisTemplate.opsForValue().set(
                metaKey,
                CacheValueEnvelope.encodeValue(objectMapper.writeValueAsString(poisonedMeta)),
                Duration.ofMinutes(5)
        );
        cacheRedisTemplate.opsForValue().set(stockKey, "V:999", Duration.ofMinutes(1));

        String userToken = createUserAndGetToken("user_cache_core_t7");
        HttpHeaders userHeaders = createAuthHeaders(userToken);

        // Cart validation must reject qty=6 using authoritative MySQL stock=5 (not cached 999)
        ResponseEntity<JsonNode> overStockRes = restTemplate.postForEntity(
                "/api/cart/items",
                new HttpEntity<>(CartRequestDto.builder().productId(productId).quantity(6).build(), userHeaders),
                JsonNode.class
        );
        assertThat(overStockRes.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // Valid checkout for qty=2 must use MySQL authoritative price=100.0 (not cached 1.0) and deduct to 3
        restTemplate.postForEntity(
                "/api/cart/items",
                new HttpEntity<>(CartRequestDto.builder().productId(productId).quantity(2).build(), userHeaders),
                JsonNode.class
        );
        ResponseEntity<JsonNode> checkoutRes = restTemplate.postForEntity(
                "/api/orders/checkout",
                new HttpEntity<>(userHeaders),
                JsonNode.class
        );
        assertThat(checkoutRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        Integer orderId = checkoutRes.getBody().get("data").get("orderId").asInt();

        ResponseEntity<JsonNode> orderDetailRes = restTemplate.exchange(
                "/api/orders/" + orderId,
                HttpMethod.GET,
                new HttpEntity<>(userHeaders),
                JsonNode.class
        );
        assertThat(orderDetailRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(orderDetailRes.getBody().get("data").get("totalPrice").asDouble()).isEqualTo(200.0);
        Orders persistedOrder = orderRepository.findById(orderId).orElseThrow();
        assertThat(persistedOrder.getId()).isEqualTo(orderId);
        assertThat(inventoryRepository.findById(productId).orElseThrow().getStock()).isEqualTo(3);
        assertThat(cacheRedisTemplate.opsForValue().get(stockKey)).isNull();

        // Corrupt both Redis entries -> GET must fail-open to MySQL (200 OK) and self-repair Redis
        cacheRedisTemplate.opsForValue().set(metaKey, "V:{broken-json", Duration.ofMinutes(1));
        cacheRedisTemplate.opsForValue().set(stockKey, "V:not-a-number", Duration.ofMinutes(1));

        ResponseEntity<JsonNode> healedGet = restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
        assertThat(healedGet.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(healedGet.getBody().get("data").get("price").asDouble()).isEqualTo(100.0);
        assertThat(healedGet.getBody().get("data").get("stock").asInt()).isEqualTo(3);
        assertThat(cacheRedisTemplate.opsForValue().get(stockKey)).isEqualTo("V:3");
        assertThat(cacheRedisTemplate.opsForValue().get(metaKey)).contains("100.0");
    }

    @Test
    @DisplayName("T11a: SingleFlight coalesces 30 concurrent cold GETs for a hot product into exactly 1 DB transaction")
    void t11a_singleFlightCoalesces30ConcurrentColdMissesIntoSingleDbTransaction() throws Exception {
        String adminToken = createAdminAndGetToken("admin_cache_sf_t11a");
        Integer productId = createProductViaApi(adminToken, "Flash Sale Hot GPU", 95008, 30, 899.0);
        cacheRedisTemplate.delete(ProductCacheKeys.productKeys(productId));

        int concurrentRequests = 30;
        CyclicBarrier barrier = new CyclicBarrier(concurrentRequests);
        ExecutorService pool = Executors.newFixedThreadPool(concurrentRequests);

        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        try {
            stats.clear();
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
            for (int i = 0; i < concurrentRequests; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
                }));
            }

            for (Future<ResponseEntity<JsonNode>> future : futures) {
                ResponseEntity<JsonNode> res = future.get(15, TimeUnit.SECONDS);
                assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(res.getBody().get("data").get("price").asDouble()).isEqualTo(899.0);
                assertThat(res.getBody().get("data").get("stock").asInt()).isEqualTo(30);
            }

            // Singleflight + Leader double-check MGET guarantees exactly 1 DB read transaction across 30 threads
            assertThat(stats.getTransactionCount()).isEqualTo(1L);
            assertThat(stats.getSessionOpenCount()).isEqualTo(1L);

            // Subsequent GET is a pure Cache HIT with 0 DB transactions
            stats.clear();
            ResponseEntity<JsonNode> warmGet = restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
            assertThat(warmGet.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(stats.getTransactionCount()).isZero();
        } finally {
            stats.setStatisticsEnabled(false);
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("T11b: SingleFlight coalesces 20 concurrent cold GETs for a nonexistent ID into 1 DB transaction + negative cache")
    void t11b_singleFlightCoalesces20ConcurrentMissingProductRequestsIntoSingleDbTransaction() throws Exception {
        int missingId = 999_992;
        cacheRedisTemplate.delete(ProductCacheKeys.productKeys(missingId));

        int concurrentRequests = 20;
        CyclicBarrier barrier = new CyclicBarrier(concurrentRequests);
        ExecutorService pool = Executors.newFixedThreadPool(concurrentRequests);

        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        try {
            stats.clear();
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
            for (int i = 0; i < concurrentRequests; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return restTemplate.getForEntity("/api/products/" + missingId, JsonNode.class);
                }));
            }

            for (Future<ResponseEntity<JsonNode>> future : futures) {
                ResponseEntity<JsonNode> res = future.get(15, TimeUnit.SECONDS);
                assertThat(res.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            }

            assertThat(stats.getTransactionCount()).isEqualTo(1L);
            assertThat(cacheRedisTemplate.opsForValue().get(ProductCacheKeys.metaKey(missingId)))
                    .isEqualTo(CacheValueEnvelope.NEGATIVE_SENTINEL);
        } finally {
            stats.setStatisticsEnabled(false);
            pool.shutdownNow();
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
}
