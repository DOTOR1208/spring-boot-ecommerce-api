package com.ecommerce.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.ecommerce.cache.ProductCacheKeys;
import com.ecommerce.dto.request.CartRequestDto;
import com.ecommerce.dto.request.ProductRequestDto;
import com.ecommerce.model.Inventory;
import com.ecommerce.model.Product;
import com.ecommerce.service.ProductService;
import com.fasterxml.jackson.databind.JsonNode;

@DisplayName("Product Catalog Full Integration Tests (MySQL Testcontainers)")
class ProductCatalogIntegrationTest extends BaseIntegrationTest {

    @Autowired
    @Qualifier("stringRedisTemplate")
    private StringRedisTemplate cacheRedisTemplate;

    @Autowired
    private ProductService productService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    @DisplayName("Admin create product: persists in real MySQL and returns 200 OK")
    void adminCreateProduct_ValidPayload_PersistsInMySQLAndReturns200() {
        String adminToken = createAdminAndGetToken("admin_catalog_1");
        HttpHeaders headers = createAuthHeaders(adminToken);

        ProductRequestDto request = ProductRequestDto.builder()
                .name("MacBook Pro 14 M4")
                .description("Latest Apple Silicon")
                .itemCode(7001)
                .manufacturer("Apple")
                .category("Laptop")
                .stock(15)
                .price(1999.99)
                .build();

        HttpEntity<ProductRequestDto> entity = new HttpEntity<>(request, headers);

        ResponseEntity<JsonNode> response = restTemplate.postForEntity(
                "/api/products",
                entity,
                JsonNode.class
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().get("operationType").asText()).isEqualTo("SUCCESS");
        assertThat(response.getBody().get("data").get("name").asText()).isEqualTo("MacBook Pro 14 M4");

        // Verify entity persisted in real MySQL container
        Optional<Product> persisted = productRepository.findByItemCode(7001);
        assertThat(persisted).isPresent();
        assertThat(persisted.get().getPrice()).isEqualTo(1999.99);
        Optional<Inventory> persistedInventory = inventoryRepository.findById(persisted.get().getId());
        assertThat(persistedInventory).isPresent();
        assertThat(persistedInventory.get().getStock()).isEqualTo(15);
    }

    @Test
    @DisplayName("RBAC check: Regular user attempting to create product gets 403 Forbidden")
    void userCreateProduct_Forbidden_Returns403() {
        String userToken = createUserAndGetToken("regular_user_catalog");
        HttpHeaders headers = createAuthHeaders(userToken);

        ProductRequestDto request = ProductRequestDto.builder()
                .name("Hacker Product")
                .itemCode(7002)
                .stock(10)
                .price(99.0)
                .build();

        HttpEntity<ProductRequestDto> entity = new HttpEntity<>(request, headers);

        ResponseEntity<JsonNode> response = restTemplate.postForEntity(
                "/api/products",
                entity,
                JsonNode.class
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("Public browsing: client without token can view product catalog")
    void publicBrowseProducts_WithoutToken_ReturnsProductList() {
        String adminToken = createAdminAndGetToken("admin_catalog_browse");
        HttpHeaders headers = createAuthHeaders(adminToken);
        ProductRequestDto request = ProductRequestDto.builder()
                .name("Dell UltraSharp 32")
                .itemCode(7003)
                .stock(8)
                .price(899.0)
                .build();
        restTemplate.postForEntity("/api/products", new HttpEntity<>(request, headers), JsonNode.class);

        ResponseEntity<JsonNode> response = restTemplate.getForEntity(
                "/api/products",
                JsonNode.class
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().get("operationType").asText()).isEqualTo("SUCCESS");
    }

    @Test
    @DisplayName("Public search: search products by name returns matching items")
    void publicSearchProducts_MatchingName_ReturnsFilteredPage() {
        String adminToken = createAdminAndGetToken("admin_catalog_search");
        HttpHeaders headers = createAuthHeaders(adminToken);
        ProductRequestDto request = ProductRequestDto.builder()
                .name("Sony WH-1000XM5 Headphones")
                .itemCode(7004)
                .stock(20)
                .price(399.0)
                .build();
        restTemplate.postForEntity("/api/products", new HttpEntity<>(request, headers), JsonNode.class);

        ResponseEntity<JsonNode> response = restTemplate.getForEntity(
                "/api/products/search?name=Sony",
                JsonNode.class
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().get("data").toString()).contains("Sony WH-1000XM5");
    }

    @Test
    @DisplayName("Duplicate itemCode: Admin attempting duplicate itemCode gets 400 Bad Request")
    void adminCreateProduct_DuplicateItemCode_ReturnsBadRequest() {
        String adminToken = createAdminAndGetToken("admin_catalog_dup");
        HttpHeaders headers = createAuthHeaders(adminToken);

        ProductRequestDto product1 = ProductRequestDto.builder()
                .name("Product Original")
                .itemCode(7005)
                .stock(5)
                .price(50.0)
                .build();
        restTemplate.postForEntity("/api/products", new HttpEntity<>(product1, headers), JsonNode.class);

        ProductRequestDto duplicate = ProductRequestDto.builder()
                .name("Product Duplicate Code")
                .itemCode(7005)
                .stock(10)
                .price(60.0)
                .build();

        ResponseEntity<JsonNode> response = restTemplate.postForEntity(
                "/api/products",
                new HttpEntity<>(duplicate, headers),
                JsonNode.class
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().get("operationType").asText()).isEqualTo("FAILURE");
    }

    @Test
    @DisplayName("SQL Injection protection: search payload is neutralized by parameterized JPA query")
    void publicSearchProducts_SqlInjectionPayload_ReturnsEmptySafeResult() {
        String adminToken = createAdminAndGetToken("admin_catalog_sqli");
        HttpHeaders headers = createAuthHeaders(adminToken);
        ProductRequestDto product = ProductRequestDto.builder()
                .name("Safe Product Item")
                .itemCode(7006)
                .stock(5)
                .price(99.0)
                .build();
        restTemplate.postForEntity("/api/products", new HttpEntity<>(product, headers), JsonNode.class);

        ResponseEntity<JsonNode> response = restTemplate.getForEntity(
                "/api/products/search?name={payload}",
                JsonNode.class,
                "' OR '1'='1"
        );

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().get("operationType").asText()).isEqualTo("SUCCESS");
        assertThat(response.getBody().get("data").get("content")).isEmpty();
    }

    @Test
    @DisplayName("Redis Cache-Aside: caches product on first GET (miss -> hit) and evicts on PUT update")
    void productCache_MissThenHitAndEvictOnUpdate() {
        String adminToken = createAdminAndGetToken("admin_cache_1");
        HttpHeaders headers = createAuthHeaders(adminToken);

        ProductRequestDto createReq = ProductRequestDto.builder()
                .name("Keychron Q1 Pro")
                .itemCode(7010)
                .stock(20)
                .price(199.0)
                .build();
        JsonNode created = restTemplate.postForEntity("/api/products", new HttpEntity<>(createReq, headers), JsonNode.class)
                .getBody().get("data");
        Integer productId = created.get("id").asInt();

        String metaKey = ProductCacheKeys.metaKey(productId);
        String stockKey = ProductCacheKeys.stockKey(productId);
        assertThat(cacheRedisTemplate.opsForValue().get(metaKey)).isNull();
        assertThat(cacheRedisTemplate.opsForValue().get(stockKey)).isNull();

        // First GET -> Cache Miss -> populates Redis meta and stock keys
        ResponseEntity<JsonNode> firstGet = restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
        assertThat(firstGet.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(firstGet.getBody().get("data").get("price").asDouble()).isEqualTo(199.0);
        assertThat(cacheRedisTemplate.opsForValue().get(metaKey)).contains("199.0");
        assertThat(cacheRedisTemplate.opsForValue().get(stockKey)).isEqualTo("V:20");

        // Second GET -> Cache Hit (served from Redis)
        ResponseEntity<JsonNode> secondGet = restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
        assertThat(secondGet.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(secondGet.getBody().get("data").get("price").asDouble()).isEqualTo(199.0);

        // Update product metadata -> Evicts ONLY meta key, keeps stock key warm
        ProductRequestDto updateReq = ProductRequestDto.builder()
                .name("Keychron Q1 Pro V2")
                .itemCode(7010)
                .stock(20)
                .price(229.0)
                .build();
        restTemplate.exchange("/api/products/" + productId, HttpMethod.PUT, new HttpEntity<>(updateReq, headers), JsonNode.class);
        assertThat(cacheRedisTemplate.opsForValue().get(metaKey)).isNull();
        assertThat(cacheRedisTemplate.opsForValue().get(stockKey)).isEqualTo("V:20");

        // Next GET -> fetches fresh metadata from MySQL and re-caches
        ResponseEntity<JsonNode> thirdGet = restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
        assertThat(thirdGet.getBody().get("data").get("price").asDouble()).isEqualTo(229.0);
        assertThat(cacheRedisTemplate.opsForValue().get(metaKey)).contains("229.0");
    }

    @Test
    @DisplayName("Redis Cache Eviction: checkout evicts product cache so stock reflects updated DB quantity")
    void checkout_EvictsProductCacheToPreventStaleStock() {
        String adminToken = createAdminAndGetToken("admin_cache_checkout");
        ProductRequestDto createReq = ProductRequestDto.builder()
                .name("Logitech MX Anywhere 3S Cache")
                .itemCode(7011)
                .stock(10)
                .price(99.0)
                .build();
        Integer productId = restTemplate.postForEntity(
                "/api/products",
                new HttpEntity<>(createReq, createAuthHeaders(adminToken)),
                JsonNode.class
        ).getBody().get("data").get("id").asInt();

        // Warm up product cache with stock = 10
        ResponseEntity<JsonNode> beforeCheckout = restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
        assertThat(beforeCheckout.getBody().get("data").get("stock").asInt()).isEqualTo(10);

        // Regular user adds 2 units and checks out
        String userToken = createUserAndGetToken("user_cache_checkout");
        HttpHeaders userHeaders = createAuthHeaders(userToken);
        restTemplate.postForEntity("/api/cart/items",
                new HttpEntity<>(CartRequestDto.builder().productId(productId).quantity(2).build(), userHeaders),
                JsonNode.class);
        ResponseEntity<JsonNode> checkoutRes = restTemplate.postForEntity(
                "/api/orders/checkout",
                new HttpEntity<>(userHeaders),
                JsonNode.class);
        assertThat(checkoutRes.getStatusCode()).isEqualTo(HttpStatus.OK);

        // Product GET must return fresh stock = 8 (not stale cached 10)
        ResponseEntity<JsonNode> afterCheckout = restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
        assertThat(afterCheckout.getBody().get("data").get("stock").asInt()).isEqualTo(8);
    }

    @Test
    @DisplayName("DR5: Cache eviction is deferred to AFTER_COMMIT (rollback does NOT evict valid cache)")
    void productCacheEviction_DeferredToAfterCommit_RollbackPreservesValidCache() {
        String adminToken = createAdminAndGetToken("admin_cache_rollback");
        ProductRequestDto createReq = ProductRequestDto.builder()
                .name("Keychron K2 Rollback Test")
                .itemCode(7012)
                .stock(15)
                .price(120.0)
                .build();
        Integer productId = restTemplate.postForEntity(
                "/api/products",
                new HttpEntity<>(createReq, createAuthHeaders(adminToken)),
                JsonNode.class
        ).getBody().get("data").get("id").asInt();

        // Warm up product cache with price = 120.0
        ResponseEntity<JsonNode> warmed = restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
        assertThat(warmed.getStatusCode()).isEqualTo(HttpStatus.OK);
        String metaKey = ProductCacheKeys.metaKey(productId);
        String stockKey = ProductCacheKeys.stockKey(productId);
        assertThat(cacheRedisTemplate.opsForValue().get(metaKey)).contains("120.0");
        assertThat(cacheRedisTemplate.opsForValue().get(stockKey)).isEqualTo("V:15");

        // Update product inside a transaction that rolls back -> cache MUST NOT be evicted
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        txTemplate.executeWithoutResult(status -> {
            ProductRequestDto rolledBackReq = ProductRequestDto.builder()
                    .name("Keychron K2 Rolled Back")
                    .itemCode(7012)
                    .stock(15)
                    .price(999.0)
                    .build();
            productService.updateProduct(productId, rolledBackReq);
            status.setRollbackOnly();
        });

        assertThat(cacheRedisTemplate.opsForValue().get(metaKey)).contains("120.0");
        assertThat(cacheRedisTemplate.opsForValue().get(stockKey)).isEqualTo("V:15");

        // Now commit a real update -> meta cache MUST be evicted after commit (stock remains warm)
        ProductRequestDto committedReq = ProductRequestDto.builder()
                .name("Keychron K2 Committed")
                .itemCode(7012)
                .stock(15)
                .price(150.0)
                .build();
        ResponseEntity<JsonNode> putRes = restTemplate.exchange(
                "/api/products/" + productId,
                HttpMethod.PUT,
                new HttpEntity<>(committedReq, createAuthHeaders(adminToken)),
                JsonNode.class
        );
        assertThat(putRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(cacheRedisTemplate.opsForValue().get(metaKey)).isNull();
        assertThat(cacheRedisTemplate.opsForValue().get(stockKey)).isEqualTo("V:15");

        ResponseEntity<JsonNode> afterCommitGet = restTemplate.getForEntity("/api/products/" + productId, JsonNode.class);
        assertThat(afterCommitGet.getBody().get("data").get("price").asDouble()).isEqualTo(150.0);
    }
}
