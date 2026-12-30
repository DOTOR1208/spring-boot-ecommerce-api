package com.ecommerce.controller;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.ecommerce.cache.CacheCircuitBreaker;
import com.ecommerce.cache.CacheEvictionResult;
import com.ecommerce.cache.CatalogDbBulkhead;
import com.ecommerce.cache.ProductCacheProperties;
import com.ecommerce.handler.GlobalExceptionHandler;
import com.ecommerce.security.CustomAccessDeniedHandler;
import com.ecommerce.security.CustomAuthenticationEntryPoint;
import com.ecommerce.security.JwtAuthenticationFilter;
import com.ecommerce.security.SecurityConfiguration;
import com.ecommerce.service.ProductCacheService;
import com.ecommerce.service.TokenBlacklistService;
import com.ecommerce.utils.JwtUtils;

@WebMvcTest(AdminCacheController.class)
@Import({
        SecurityConfiguration.class,
        JwtAuthenticationFilter.class,
        CustomAccessDeniedHandler.class,
        CustomAuthenticationEntryPoint.class,
        GlobalExceptionHandler.class
})
@DisplayName("AdminCacheController Slice Tests (R7)")
class AdminCacheControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ProductCacheService productCacheService;

    @MockitoBean
    private CacheCircuitBreaker circuitBreaker;

    @MockitoBean
    private CatalogDbBulkhead dbBulkhead;

    @MockitoBean
    private ProductCacheProperties properties;

    @MockitoBean
    private JwtUtils jwtUtils;

    @MockitoBean
    private UserDetailsService userDetailsService;

    @MockitoBean
    private TokenBlacklistService tokenBlacklistService;

    @Test
    @DisplayName("Anonymous requests to /evict and /status are rejected with 401")
    void anonymousRequests_Return401() throws Exception {
        mockMvc.perform(post("/api/admin/cache/products/10/evict"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/admin/cache/products/status"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("ROLE_USER requests to /evict and /status are rejected with 403")
    void userRoleRequests_Return403() throws Exception {
        mockMvc.perform(post("/api/admin/cache/products/10/evict").with(user("customer").roles("USER")))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/admin/cache/products/status").with(user("customer").roles("USER")))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("ROLE_ADMIN evict with id <= 0 returns 400 Bad Request")
    void adminEvict_NonPositiveId_Returns400() throws Exception {
        mockMvc.perform(post("/api/admin/cache/products/0/evict").with(user("admin").roles("ADMIN")))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("ROLE_ADMIN evict returns 200 OK with evictedKeys on EVICTED")
    void adminEvict_Success_Returns200() throws Exception {
        when(productCacheService.evictProductByAdmin(42)).thenReturn(CacheEvictionResult.EVICTED);

        mockMvc.perform(post("/api/admin/cache/products/42/evict").with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.productId").value(42))
                .andExpect(jsonPath("$.data.status").value("EVICTED"))
                .andExpect(jsonPath("$.data.evictedKeys[0]").value("cache:product:v1:{42}:meta"))
                .andExpect(jsonPath("$.data.evictedKeys[1]").value("cache:product:v1:{42}:stock"));
    }

    @Test
    @DisplayName("ROLE_ADMIN evict returns 503 SERVICE_UNAVAILABLE when CircuitBreaker is OPEN or Redis errors")
    void adminEvict_CircuitBreakerOpenOrError_Returns503() throws Exception {
        when(productCacheService.evictProductByAdmin(42))
                .thenReturn(CacheEvictionResult.SKIPPED_CIRCUIT_BREAKER);

        mockMvc.perform(post("/api/admin/cache/products/42/evict").with(user("admin").roles("ADMIN")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.domain").value("cache"));

        when(productCacheService.evictProductByAdmin(43)).thenReturn(CacheEvictionResult.ERROR);

        mockMvc.perform(post("/api/admin/cache/products/43/evict").with(user("admin").roles("ADMIN")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));
    }

    @Test
    @DisplayName("ROLE_ADMIN status returns operational snapshot of CB, Bulkhead, SingleFlight, and flags")
    void adminStatus_ReturnsOperationalSnapshot() throws Exception {
        when(circuitBreaker.getState()).thenReturn(CacheCircuitBreaker.State.CLOSED);
        when(circuitBreaker.getConsecutiveFailures()).thenReturn(0);
        when(dbBulkhead.getMaxPermits()).thenReturn(10);
        when(dbBulkhead.getAvailablePermits()).thenReturn(8);
        when(dbBulkhead.getInFlightCount()).thenReturn(2);
        when(productCacheService.getSingleFlightInFlightCount()).thenReturn(1);
        when(properties.isEnabled()).thenReturn(true);
        when(properties.isRateLimitEnabled()).thenReturn(true);

        mockMvc.perform(get("/api/admin/cache/products/status").with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.circuitBreakerState").value("CLOSED"))
                .andExpect(jsonPath("$.data.bulkheadMaxPermits").value(10))
                .andExpect(jsonPath("$.data.bulkheadAvailablePermits").value(8))
                .andExpect(jsonPath("$.data.bulkheadInFlight").value(2))
                .andExpect(jsonPath("$.data.singleFlightInFlight").value(1))
                .andExpect(jsonPath("$.data.cacheEnabled").value(true))
                .andExpect(jsonPath("$.data.rateLimitEnabled").value(true));
    }
}
