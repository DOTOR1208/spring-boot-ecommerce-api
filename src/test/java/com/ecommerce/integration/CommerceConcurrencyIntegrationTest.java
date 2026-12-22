package com.ecommerce.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestTemplate;

import com.ecommerce.dto.request.AdjustStockRequest;
import com.ecommerce.dto.request.CartRequestDto;
import com.ecommerce.dto.request.ProductRequestDto;
import com.ecommerce.model.Cart;
import com.ecommerce.model.CartItem;
import com.ecommerce.model.Inventory;
import com.ecommerce.model.Product;
import com.ecommerce.model.Role;
import com.ecommerce.model.User;
import com.ecommerce.repository.CartItemRepository;
import com.ecommerce.repository.CartRepository;
import com.ecommerce.repository.OrderRepository;
import com.ecommerce.security.CustomUserDetails;
import com.ecommerce.service.impl.CartProvisioningService;
import com.ecommerce.utils.DatabaseConstraintUtils;
import com.fasterxml.jackson.databind.JsonNode;

@DisplayName("Commerce Layer DB Concurrency Integration Tests (M1-M9 on MySQL 8.0 Testcontainers)")
class CommerceConcurrencyIntegrationTest extends BaseIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private CartRepository cartRepository;

    @Autowired
    private CartItemRepository cartItemRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private CartProvisioningService cartProvisioningService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private RestTemplate createPatchCapableRestTemplate() {
        RestTemplate rt = new RestTemplate(new JdkClientHttpRequestFactory());
        rt.setErrorHandler(new DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(org.springframework.http.client.ClientHttpResponse response) {
                return false;
            }
        });
        return rt;
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private Integer createProductViaApi(String adminToken, String name, int itemCode, int stock, double price) {
        ProductRequestDto req = ProductRequestDto.builder()
                .name(name)
                .description("Concurrency test product")
                .itemCode(itemCode)
                .manufacturer("TestMfg")
                .category("TestCat")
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

    /**
     * Creates a user directly in DB WITHOUT creating a Cart (unlike /api/auth/signup),
     * so we can test concurrent cart provisioning scenarios M5a/M5b/M5c.
     */
    private String createUserWithoutCartAndGetToken(String username) {
        Role userRole = roleRepository.findFirstByName("USER")
                .orElseGet(() -> roleRepository.save(Role.builder().name("USER").description("User Role").build()));
        User user = User.builder()
                .name("NoCart " + username)
                .userName(username)
                .password(passwordEncoder.encode("Password123!"))
                .email(username + "@example.com")
                .roles(List.of(userRole))
                .deleted(false)
                .build();
        User savedUser = userRepository.saveAndFlush(user);
        return jwtUtils.generateToken(new CustomUserDetails(savedUser), UUID.randomUUID().toString());
    }

    @Test
    @DisplayName("M1: Checkout vs Checkout (Overselling) - 10 users compete for stock=5 -> exactly 5 OK, 5 400, stock=0, 5 orders")
    void m1_concurrentCheckout_preventsOverselling() throws Exception {
        String adminToken = createAdminAndGetToken("admin_m1");
        Integer productId = createProductViaApi(adminToken, "M1 Limited GPU", 9101, 5, 500.0);

        int numBuyers = 10;
        List<String> buyerTokens = new ArrayList<>();
        List<User> buyers = new ArrayList<>();
        for (int i = 0; i < numBuyers; i++) {
            String username = "m1_buyer_" + i;
            String token = createUserAndGetToken(username);
            buyerTokens.add(token);
            buyers.add(userRepository.findByUserName(username).orElseThrow());

            ResponseEntity<JsonNode> addRes = restTemplate.postForEntity(
                    "/api/cart/items",
                    new HttpEntity<>(CartRequestDto.builder().productId(productId).quantity(1).build(),
                            createAuthHeaders(token)),
                    JsonNode.class
            );
            assertThat(addRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        ExecutorService executor = Executors.newFixedThreadPool(numBuyers);
        CountDownLatch readyLatch = new CountDownLatch(numBuyers);
        CountDownLatch startLatch = new CountDownLatch(1);

        try {
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
            for (String token : buyerTokens) {
                futures.add(executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.postForEntity(
                            "/api/orders/checkout",
                            new HttpEntity<>(createAuthHeaders(token)),
                            JsonNode.class
                    );
                }));
            }

            assertThat(readyLatch.await(10, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();

            int successCount = 0;
            int badRequestCount = 0;
            for (Future<ResponseEntity<JsonNode>> future : futures) {
                ResponseEntity<JsonNode> res = future.get(20, TimeUnit.SECONDS);
                if (res.getStatusCode() == HttpStatus.OK) {
                    successCount++;
                } else if (res.getStatusCode() == HttpStatus.BAD_REQUEST) {
                    badRequestCount++;
                } else {
                    throw new AssertionError("Unexpected status in M1: " + res.getStatusCode() + " body=" + res.getBody());
                }
            }

            assertThat(successCount).isEqualTo(5);
            assertThat(badRequestCount).isEqualTo(5);

            Inventory finalInventory = inventoryRepository.findById(productId).orElseThrow();
            assertThat(finalInventory.getStock()).isZero();

            long totalOrdersCreated = buyers.stream()
                    .mapToLong(u -> orderRepository.findByUserOrderByOrderDateDesc(u).size())
                    .sum();
            assertThat(totalOrdersCreated).isEqualTo(5);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("M2: Double-Submit Checkout (Same User) - 4 concurrent checkouts -> 1 OK, 3 400, 1 order, cart empty")
    void m2_doubleSubmitCheckout_sameUser_createsExactlyOneOrder() throws Exception {
        String adminToken = createAdminAndGetToken("admin_m2");
        Integer productId = createProductViaApi(adminToken, "M2 Mechanical Keyboard", 9102, 10, 150.0);

        String userToken = createUserAndGetToken("m2_buyer");
        User buyer = userRepository.findByUserName("m2_buyer").orElseThrow();

        ResponseEntity<JsonNode> addRes = restTemplate.postForEntity(
                "/api/cart/items",
                new HttpEntity<>(CartRequestDto.builder().productId(productId).quantity(2).build(),
                        createAuthHeaders(userToken)),
                JsonNode.class
        );
        assertThat(addRes.getStatusCode()).isEqualTo(HttpStatus.OK);

        int threads = 4;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch readyLatch = new CountDownLatch(threads);
        CountDownLatch startLatch = new CountDownLatch(1);

        try {
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.postForEntity(
                            "/api/orders/checkout",
                            new HttpEntity<>(createAuthHeaders(userToken)),
                            JsonNode.class
                    );
                }));
            }

            assertThat(readyLatch.await(10, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();

            int successCount = 0;
            int badRequestCount = 0;
            for (Future<ResponseEntity<JsonNode>> future : futures) {
                ResponseEntity<JsonNode> res = future.get(20, TimeUnit.SECONDS);
                if (res.getStatusCode() == HttpStatus.OK) {
                    successCount++;
                } else if (res.getStatusCode() == HttpStatus.BAD_REQUEST) {
                    badRequestCount++;
                } else {
                    throw new AssertionError("Unexpected status in M2: " + res.getStatusCode() + " body=" + res.getBody());
                }
            }

            assertThat(successCount).isEqualTo(1);
            assertThat(badRequestCount).isEqualTo(3);
            assertThat(inventoryRepository.findById(productId).orElseThrow().getStock()).isEqualTo(8);
            assertThat(orderRepository.findByUserOrderByOrderDateDesc(buyer)).hasSize(1);

            Cart cart = cartRepository.findByUser(buyer).orElseThrow();
            assertThat(cartItemRepository.findByCart(cart)).isEmpty();
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("M3: Cross-Product Checkout (A,B vs B,A) - deterministic productId ASC ordering avoids deadlock in test workload")
    void m3_crossProductCheckout_consistentOrderNoObservedDeadlock() throws Exception {
        String adminToken = createAdminAndGetToken("admin_m3");
        Integer productA = createProductViaApi(adminToken, "M3 Product A", 9103, 20, 50.0);
        Integer productB = createProductViaApi(adminToken, "M3 Product B", 9104, 20, 75.0);

        String user1Token = createUserAndGetToken("m3_user1");
        String user2Token = createUserAndGetToken("m3_user2");

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            int rounds = 3;
            for (int r = 0; r < rounds; r++) {
                // User 1 adds A then B
                restTemplate.postForEntity("/api/cart/items",
                        new HttpEntity<>(CartRequestDto.builder().productId(productA).quantity(1).build(),
                                createAuthHeaders(user1Token)), JsonNode.class);
                restTemplate.postForEntity("/api/cart/items",
                        new HttpEntity<>(CartRequestDto.builder().productId(productB).quantity(1).build(),
                                createAuthHeaders(user1Token)), JsonNode.class);

                // User 2 adds B then A
                restTemplate.postForEntity("/api/cart/items",
                        new HttpEntity<>(CartRequestDto.builder().productId(productB).quantity(1).build(),
                                createAuthHeaders(user2Token)), JsonNode.class);
                restTemplate.postForEntity("/api/cart/items",
                        new HttpEntity<>(CartRequestDto.builder().productId(productA).quantity(1).build(),
                                createAuthHeaders(user2Token)), JsonNode.class);

                CountDownLatch readyLatch = new CountDownLatch(2);
                CountDownLatch startLatch = new CountDownLatch(1);

                Future<ResponseEntity<JsonNode>> f1 = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.postForEntity("/api/orders/checkout",
                            new HttpEntity<>(createAuthHeaders(user1Token)), JsonNode.class);
                });
                Future<ResponseEntity<JsonNode>> f2 = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.postForEntity("/api/orders/checkout",
                            new HttpEntity<>(createAuthHeaders(user2Token)), JsonNode.class);
                });

                assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
                startLatch.countDown();

                assertThat(f1.get(15, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
                assertThat(f2.get(15, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
            }

            assertThat(inventoryRepository.findById(productA).orElseThrow().getStock()).isEqualTo(14);
            assertThat(inventoryRepository.findById(productB).orElseThrow().getStock()).isEqualTo(14);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("M4: Concurrent addToCart (Same & Multi Product) - no lost updates or duplicate cart_items")
    void m4_concurrentAddToCart_sameAndMultiProduct() throws Exception {
        String adminToken = createAdminAndGetToken("admin_m4");
        Integer productA = createProductViaApi(adminToken, "M4 Product A", 9105, 50, 10.0);
        Integer productB = createProductViaApi(adminToken, "M4 Product B", 9106, 50, 20.0);

        String userToken = createUserAndGetToken("m4_shopper");
        User shopper = userRepository.findByUserName("m4_shopper").orElseThrow();

        // Part 1: 5 concurrent addToCart(A, qty=1)
        int sameProductThreads = 5;
        ExecutorService executor = Executors.newFixedThreadPool(sameProductThreads);
        CountDownLatch ready1 = new CountDownLatch(sameProductThreads);
        CountDownLatch start1 = new CountDownLatch(1);
        try {
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
            for (int i = 0; i < sameProductThreads; i++) {
                futures.add(executor.submit(() -> {
                    ready1.countDown();
                    start1.await(5, TimeUnit.SECONDS);
                    return restTemplate.postForEntity(
                            "/api/cart/items",
                            new HttpEntity<>(CartRequestDto.builder().productId(productA).quantity(1).build(),
                                    createAuthHeaders(userToken)),
                            JsonNode.class
                    );
                }));
            }
            assertThat(ready1.await(10, TimeUnit.SECONDS)).isTrue();
            start1.countDown();

            for (Future<ResponseEntity<JsonNode>> f : futures) {
                assertThat(f.get(15, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
            }

            Cart cart = cartRepository.findByUser(shopper).orElseThrow();
            List<CartItem> itemsAfterPart1 = cartItemRepository.findByCart(cart);
            assertThat(itemsAfterPart1).hasSize(1);
            assertThat(itemsAfterPart1.get(0).getQuantity()).isEqualTo(5);

            // Part 2: Concurrent addToCart(A, qty=2) and addToCart(B, qty=3) on same cart
            CountDownLatch ready2 = new CountDownLatch(2);
            CountDownLatch start2 = new CountDownLatch(1);
            Future<ResponseEntity<JsonNode>> fA = executor.submit(() -> {
                ready2.countDown();
                start2.await(5, TimeUnit.SECONDS);
                return restTemplate.postForEntity(
                        "/api/cart/items",
                        new HttpEntity<>(CartRequestDto.builder().productId(productA).quantity(2).build(),
                                createAuthHeaders(userToken)),
                        JsonNode.class
                );
            });
            Future<ResponseEntity<JsonNode>> fB = executor.submit(() -> {
                ready2.countDown();
                start2.await(5, TimeUnit.SECONDS);
                return restTemplate.postForEntity(
                        "/api/cart/items",
                        new HttpEntity<>(CartRequestDto.builder().productId(productB).quantity(3).build(),
                                createAuthHeaders(userToken)),
                        JsonNode.class
                );
            });

            assertThat(ready2.await(5, TimeUnit.SECONDS)).isTrue();
            start2.countDown();

            assertThat(fA.get(15, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(fB.get(15, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);

            List<CartItem> itemsAfterPart2 = cartItemRepository.findByCart(cart);
            assertThat(itemsAfterPart2).hasSize(2);
            int qtyA = itemsAfterPart2.stream()
                    .filter(ci -> ci.getProduct().getId().equals(productA))
                    .findFirst().orElseThrow().getQuantity();
            int qtyB = itemsAfterPart2.stream()
                    .filter(ci -> ci.getProduct().getId().equals(productB))
                    .findFirst().orElseThrow().getQuantity();
            assertThat(qtyA).isEqualTo(7);
            assertThat(qtyB).isEqualTo(3);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("M5a/b/c: Concurrent getCart, REPEATABLE READ snapshot visibility, and concurrent addToCart without Cart (no gap-lock self-deadlock)")
    void m5_cartProvisioning_snapshotVisibility_andNoGapLockSelfDeadlock() throws Exception {
        String adminToken = createAdminAndGetToken("admin_m5");
        Integer productId = createProductViaApi(adminToken, "M5 Provisioning Product", 9107, 50, 30.0);

        // M5a: 5 concurrent GET /api/cart for user without a cart
        String tokenM5a = createUserWithoutCartAndGetToken("m5a_user");
        User userM5a = userRepository.findByUserName("m5a_user").orElseThrow();
        ExecutorService executor = Executors.newFixedThreadPool(5);
        try {
            CountDownLatch readyA = new CountDownLatch(5);
            CountDownLatch startA = new CountDownLatch(1);
            List<Future<ResponseEntity<JsonNode>>> futuresA = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                futuresA.add(executor.submit(() -> {
                    readyA.countDown();
                    startA.await(5, TimeUnit.SECONDS);
                    return restTemplate.exchange("/api/cart", HttpMethod.GET,
                            new HttpEntity<>(createAuthHeaders(tokenM5a)), JsonNode.class);
                }));
            }
            assertThat(readyA.await(10, TimeUnit.SECONDS)).isTrue();
            startA.countDown();

            for (Future<ResponseEntity<JsonNode>> f : futuresA) {
                assertThat(f.get(15, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
            }
            assertThat(cartRepository.findByUser(userM5a)).isPresent();

            // M5b: Explicit REPEATABLE READ snapshot visibility scenario B
            createUserWithoutCartAndGetToken("m5b_user");
            User userM5b = userRepository.findByUserName("m5b_user").orElseThrow();
            TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
            txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

            Integer visibleCartId = txTemplate.execute(status -> {
                // Step 1: Outer Tx A opens REPEATABLE READ snapshot -> sees no Cart
                assertThat(cartRepository.findByUser(userM5b)).isEmpty();

                // Step 2: Concurrent Tx B (REQUIRES_NEW) inserts and commits Cart
                Cart txBCart = cartProvisioningService.createCart(userM5b);
                assertThat(txBCart.getId()).isNotNull();

                // Step 3: Outer Tx A tries REQUIRES_NEW insert -> hits unique constraint
                boolean caughtUniqueViolation = false;
                try {
                    cartProvisioningService.createCart(userM5b);
                } catch (DataIntegrityViolationException ex) {
                    caughtUniqueViolation = DatabaseConstraintUtils.isUniqueConstraintViolation(ex);
                }
                assertThat(caughtUniqueViolation).isTrue();

                // Step 4: Outer Tx A reads via current-read locking query -> MUST see Tx B's committed Cart
                Optional<Cart> currentReadCart = cartRepository.findByUserForUpdate(userM5b);
                assertThat(currentReadCart).isPresent();
                assertThat(currentReadCart.get().getId()).isEqualTo(txBCart.getId());
                return currentReadCart.get().getId();
            });
            assertThat(visibleCartId).isNotNull();

            // M5c: 5 concurrent addToCart when user has NO cart yet -> 0 gap-lock self-deadlock, 1 cart, qty=5
            String tokenM5c = createUserWithoutCartAndGetToken("m5c_user");
            User userM5c = userRepository.findByUserName("m5c_user").orElseThrow();
            CountDownLatch readyC = new CountDownLatch(5);
            CountDownLatch startC = new CountDownLatch(1);
            List<Future<ResponseEntity<JsonNode>>> futuresC = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                futuresC.add(executor.submit(() -> {
                    readyC.countDown();
                    startC.await(5, TimeUnit.SECONDS);
                    return restTemplate.postForEntity(
                            "/api/cart/items",
                            new HttpEntity<>(CartRequestDto.builder().productId(productId).quantity(1).build(),
                                    createAuthHeaders(tokenM5c)),
                            JsonNode.class
                    );
                }));
            }
            assertThat(readyC.await(10, TimeUnit.SECONDS)).isTrue();
            startC.countDown();

            for (Future<ResponseEntity<JsonNode>> f : futuresC) {
                assertThat(f.get(15, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
            }
            Cart provisionedCart = cartRepository.findByUser(userM5c).orElseThrow();
            List<CartItem> itemsC = cartItemRepository.findByCart(provisionedCart);
            assertThat(itemsC).hasSize(1);
            assertThat(itemsC.get(0).getQuantity()).isEqualTo(5);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("M6: Concurrent createProduct (duplicate itemCode & duplicate name) -> 1 OK, 4 400, 0 500")
    void m6_concurrentCreateProduct_duplicateItemCodeAndName() throws Exception {
        String adminToken = createAdminAndGetToken("admin_m6");
        int threads = 5;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            // Part 1: Duplicate itemCode
            CountDownLatch readyCode = new CountDownLatch(threads);
            CountDownLatch startCode = new CountDownLatch(1);
            List<Future<ResponseEntity<JsonNode>>> codeFutures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                codeFutures.add(executor.submit(() -> {
                    readyCode.countDown();
                    startCode.await(5, TimeUnit.SECONDS);
                    ProductRequestDto req = ProductRequestDto.builder()
                            .name("M6 UniqueName " + idx)
                            .itemCode(9110)
                            .stock(10)
                            .price(100.0)
                            .build();
                    return restTemplate.postForEntity("/api/products",
                            new HttpEntity<>(req, createAuthHeaders(adminToken)), JsonNode.class);
                }));
            }
            assertThat(readyCode.await(10, TimeUnit.SECONDS)).isTrue();
            startCode.countDown();

            int codeOk = 0;
            int codeBadReq = 0;
            for (Future<ResponseEntity<JsonNode>> f : codeFutures) {
                ResponseEntity<JsonNode> res = f.get(15, TimeUnit.SECONDS);
                if (res.getStatusCode() == HttpStatus.OK) {
                    codeOk++;
                } else if (res.getStatusCode() == HttpStatus.BAD_REQUEST) {
                    codeBadReq++;
                } else {
                    throw new AssertionError("Unexpected status in M6 itemCode: " + res.getStatusCode());
                }
            }
            assertThat(codeOk).isEqualTo(1);
            assertThat(codeBadReq).isEqualTo(4);

            // Part 2: Duplicate name
            CountDownLatch readyName = new CountDownLatch(threads);
            CountDownLatch startName = new CountDownLatch(1);
            List<Future<ResponseEntity<JsonNode>>> nameFutures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                nameFutures.add(executor.submit(() -> {
                    readyName.countDown();
                    startName.await(5, TimeUnit.SECONDS);
                    ProductRequestDto req = ProductRequestDto.builder()
                            .name("M6 Duplicate Name")
                            .itemCode(9120 + idx)
                            .stock(10)
                            .price(100.0)
                            .build();
                    return restTemplate.postForEntity("/api/products",
                            new HttpEntity<>(req, createAuthHeaders(adminToken)), JsonNode.class);
                }));
            }
            assertThat(readyName.await(10, TimeUnit.SECONDS)).isTrue();
            startName.countDown();

            int nameOk = 0;
            int nameBadReq = 0;
            for (Future<ResponseEntity<JsonNode>> f : nameFutures) {
                ResponseEntity<JsonNode> res = f.get(15, TimeUnit.SECONDS);
                if (res.getStatusCode() == HttpStatus.OK) {
                    nameOk++;
                } else if (res.getStatusCode() == HttpStatus.BAD_REQUEST) {
                    nameBadReq++;
                } else {
                    throw new AssertionError("Unexpected status in M6 name: " + res.getStatusCode());
                }
            }
            assertThat(nameOk).isEqualTo(1);
            assertThat(nameBadReq).isEqualTo(4);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("M7: Admin updateProduct (metadata) vs Customer checkoutOrder -> both 200 OK, no false optimistic conflict, no stale stock write-back")
    void m7_adminUpdateMetadata_vs_customerCheckout_independentBoundaries() throws Exception {
        String adminToken = createAdminAndGetToken("admin_m7");
        Integer productId = createProductViaApi(adminToken, "M7 Original Name", 9130, 10, 100.0);
        Long initialVersion = productRepository.findById(productId).orElseThrow().getVersion();

        String userToken = createUserAndGetToken("m7_customer");
        restTemplate.postForEntity("/api/cart/items",
                new HttpEntity<>(CartRequestDto.builder().productId(productId).quantity(2).build(),
                        createAuthHeaders(userToken)), JsonNode.class);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch readyLatch = new CountDownLatch(2);
        CountDownLatch startLatch = new CountDownLatch(1);
        try {
            Future<ResponseEntity<JsonNode>> adminFuture = executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await(5, TimeUnit.SECONDS);
                ProductRequestDto updateReq = ProductRequestDto.builder()
                        .name("M7 Updated Metadata Name")
                        .description("Updated description")
                        .itemCode(9130)
                        .stock(10) // Stale stock in PUT payload MUST NOT overwrite Inventory
                        .price(100.0)
                        .build();
                return restTemplate.exchange("/api/products/" + productId, HttpMethod.PUT,
                        new HttpEntity<>(updateReq, createAuthHeaders(adminToken)), JsonNode.class);
            });

            Future<ResponseEntity<JsonNode>> checkoutFuture = executor.submit(() -> {
                readyLatch.countDown();
                startLatch.await(5, TimeUnit.SECONDS);
                return restTemplate.postForEntity("/api/orders/checkout",
                        new HttpEntity<>(createAuthHeaders(userToken)), JsonNode.class);
            });

            assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
            startLatch.countDown();

            assertThat(adminFuture.get(15, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(checkoutFuture.get(15, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);

            Product finalProduct = productRepository.findById(productId).orElseThrow();
            Inventory finalInventory = inventoryRepository.findById(productId).orElseThrow();

            assertThat(finalProduct.getName()).isEqualTo("M7 Updated Metadata Name");
            assertThat(finalProduct.getVersion()).isEqualTo(initialVersion + 1L);
            assertThat(finalInventory.getStock()).isEqualTo(8);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    @DisplayName("M8a/b: Concurrent adjustStock (mixed +10/-1 and competing negative -4/-4/-2 on stock=5) preserves stock invariant")
    void m8_concurrentAdjustStock_preservesStockInvariants() throws Exception {
        String adminToken = createAdminAndGetToken("admin_m8");
        RestTemplate patchClient = createPatchCapableRestTemplate();

        // M8a: Mixed +10 (x3) and -1 (x5) on initial stock = 20 -> final stock = 45
        Integer productA = createProductViaApi(adminToken, "M8a Stock Product", 9140, 20, 50.0);
        int totalThreadsA = 8;
        ExecutorService executorA = Executors.newFixedThreadPool(totalThreadsA);
        CountDownLatch readyA = new CountDownLatch(totalThreadsA);
        CountDownLatch startA = new CountDownLatch(1);
        try {
            List<Future<ResponseEntity<JsonNode>>> futuresA = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                futuresA.add(executorA.submit(() -> {
                    readyA.countDown();
                    startA.await(5, TimeUnit.SECONDS);
                    return patchClient.exchange(
                            url("/api/products/" + productA + "/stock"),
                            HttpMethod.PATCH,
                            new HttpEntity<>(AdjustStockRequest.builder().delta(10).build(),
                                    createAuthHeaders(adminToken)),
                            JsonNode.class
                    );
                }));
            }
            for (int i = 0; i < 5; i++) {
                futuresA.add(executorA.submit(() -> {
                    readyA.countDown();
                    startA.await(5, TimeUnit.SECONDS);
                    return patchClient.exchange(
                            url("/api/products/" + productA + "/stock"),
                            HttpMethod.PATCH,
                            new HttpEntity<>(AdjustStockRequest.builder().delta(-1).build(),
                                    createAuthHeaders(adminToken)),
                            JsonNode.class
                    );
                }));
            }

            assertThat(readyA.await(10, TimeUnit.SECONDS)).isTrue();
            startA.countDown();

            for (Future<ResponseEntity<JsonNode>> f : futuresA) {
                assertThat(f.get(15, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
            }
            assertThat(inventoryRepository.findById(productA).orElseThrow().getStock()).isEqualTo(45);
        } finally {
            executorA.shutdown();
        }

        // M8b: Competing negative adjustments (-4, -4, -2) on initial stock = 5
        Integer productB = createProductViaApi(adminToken, "M8b Negative Stock Product", 9141, 5, 50.0);
        int[] deltas = {-4, -4, -2};
        ExecutorService executorB = Executors.newFixedThreadPool(deltas.length);
        CountDownLatch readyB = new CountDownLatch(deltas.length);
        CountDownLatch startB = new CountDownLatch(1);
        AtomicInteger acceptedDeltaSum = new AtomicInteger(0);
        AtomicInteger acceptedCount = new AtomicInteger(0);
        AtomicInteger rejectedCount = new AtomicInteger(0);

        try {
            List<Future<Void>> futuresB = new ArrayList<>();
            for (int delta : deltas) {
                futuresB.add(executorB.submit(() -> {
                    readyB.countDown();
                    startB.await(5, TimeUnit.SECONDS);
                    ResponseEntity<JsonNode> res = patchClient.exchange(
                            url("/api/products/" + productB + "/stock"),
                            HttpMethod.PATCH,
                            new HttpEntity<>(AdjustStockRequest.builder().delta(delta).build(),
                                    createAuthHeaders(adminToken)),
                            JsonNode.class
                    );
                    if (res.getStatusCode() == HttpStatus.OK) {
                        acceptedCount.incrementAndGet();
                        acceptedDeltaSum.addAndGet(delta);
                    } else if (res.getStatusCode() == HttpStatus.BAD_REQUEST) {
                        rejectedCount.incrementAndGet();
                    } else {
                        throw new AssertionError("Unexpected status in M8b: " + res.getStatusCode());
                    }
                    return null;
                }));
            }

            assertThat(readyB.await(10, TimeUnit.SECONDS)).isTrue();
            startB.countDown();

            for (Future<Void> f : futuresB) {
                f.get(15, TimeUnit.SECONDS);
            }

            int finalStock = inventoryRepository.findById(productB).orElseThrow().getStock();
            assertThat(finalStock).isGreaterThanOrEqualTo(0);
            assertThat(finalStock).isEqualTo(5 + acceptedDeltaSum.get());
            assertThat(acceptedCount.get()).isGreaterThanOrEqualTo(1);
            assertThat(rejectedCount.get()).isGreaterThanOrEqualTo(1);
        } finally {
            executorB.shutdown();
        }
    }

    @Test
    @DisplayName("M9: Concurrent deleteProduct vs checkoutOrder preserves FK RESTRICT and prevents orphan OrderItems")
    void m9_concurrentDeleteProduct_vs_checkoutOrder_preservesReferentialIntegrity() throws Exception {
        String adminToken = createAdminAndGetToken("admin_m9");
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int trial = 0; trial < 4; trial++) {
                Integer productId = createProductViaApi(adminToken, "M9 Race Product " + trial, 9150 + trial, 5, 80.0);
                String username = "m9_buyer_" + trial;
                String userToken = createUserAndGetToken(username);
                User buyer = userRepository.findByUserName(username).orElseThrow();

                ResponseEntity<JsonNode> addRes = restTemplate.postForEntity(
                        "/api/cart/items",
                        new HttpEntity<>(CartRequestDto.builder().productId(productId).quantity(1).build(),
                                createAuthHeaders(userToken)),
                        JsonNode.class
                );
                assertThat(addRes.getStatusCode()).isEqualTo(HttpStatus.OK);

                CountDownLatch readyLatch = new CountDownLatch(2);
                CountDownLatch startLatch = new CountDownLatch(1);

                Future<ResponseEntity<JsonNode>> deleteFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.exchange(
                            "/api/products/" + productId,
                            HttpMethod.DELETE,
                            new HttpEntity<>(createAuthHeaders(adminToken)),
                            JsonNode.class
                    );
                });

                Future<ResponseEntity<JsonNode>> checkoutFuture = executor.submit(() -> {
                    readyLatch.countDown();
                    startLatch.await(5, TimeUnit.SECONDS);
                    return restTemplate.postForEntity(
                            "/api/orders/checkout",
                            new HttpEntity<>(createAuthHeaders(userToken)),
                            JsonNode.class
                    );
                });

                assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
                startLatch.countDown();

                ResponseEntity<JsonNode> deleteRes = deleteFuture.get(15, TimeUnit.SECONDS);
                ResponseEntity<JsonNode> checkoutRes = checkoutFuture.get(15, TimeUnit.SECONDS);

                // Mutual exclusion invariant: BOTH cannot succeed simultaneously
                boolean checkoutSucceeded = checkoutRes.getStatusCode() == HttpStatus.OK;
                boolean deleteSucceeded = deleteRes.getStatusCode() == HttpStatus.OK;
                assertThat(checkoutSucceeded && deleteSucceeded)
                        .as("Trial %d: checkout and delete must never both succeed", trial)
                        .isFalse();

                if (checkoutSucceeded) {
                    // Checkout won -> delete MUST fail (FK RESTRICT -> 400 or lock conflict -> 409)
                    assertThat(deleteRes.getStatusCode()).isIn(HttpStatus.BAD_REQUEST, HttpStatus.CONFLICT);
                    assertThat(productRepository.existsById(productId)).isTrue();
                    assertThat(inventoryRepository.findById(productId).orElseThrow().getStock()).isEqualTo(4);
                    assertThat(orderRepository.findByUserOrderByOrderDateDesc(buyer)).hasSize(1);
                } else if (deleteSucceeded) {
                    // Delete won -> checkout MUST NOT create order (404 / 400 / 409)
                    assertThat(checkoutRes.getStatusCode())
                            .isIn(HttpStatus.NOT_FOUND, HttpStatus.BAD_REQUEST, HttpStatus.CONFLICT);
                    assertThat(productRepository.existsById(productId)).isFalse();
                    assertThat(inventoryRepository.existsById(productId)).isFalse();
                    assertThat(orderRepository.findByUserOrderByOrderDateDesc(buyer)).isEmpty();
                } else {
                    // Both failed cleanly (e.g. FK on cart_items blocked delete while lock conflict rejected checkout)
                    assertThat(orderRepository.findByUserOrderByOrderDateDesc(buyer)).isEmpty();
                }
            }
        } finally {
            executor.shutdown();
        }
    }
}
