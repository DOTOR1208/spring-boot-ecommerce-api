package com.ecommerce.controller;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.ecommerce.cache.CacheCircuitBreaker;
import com.ecommerce.cache.CacheEvictionResult;
import com.ecommerce.cache.CatalogDbBulkhead;
import com.ecommerce.cache.ProductCacheKeys;
import com.ecommerce.cache.ProductCacheProperties;
import com.ecommerce.envelope.ErrorCode;
import com.ecommerce.envelope.ErrorResponse;
import com.ecommerce.envelope.SuccessResponse;
import com.ecommerce.exception.BadRequestException;
import com.ecommerce.service.ProductCacheService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Admin-only operational endpoints for Product Cache-Aside monitoring and targeted manual eviction.
 */
@Slf4j
@RestController
@RequestMapping("/api/admin/cache/products")
@RequiredArgsConstructor
public class AdminCacheController {

    private final ProductCacheService productCacheService;
    private final CacheCircuitBreaker circuitBreaker;
    private final CatalogDbBulkhead dbBulkhead;
    private final ProductCacheProperties properties;

    @PostMapping("/{id}/evict")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<?> evictProductCache(
            @PathVariable final Integer id,
            final Authentication authentication) {
        if (id == null || id <= 0) {
            throw new BadRequestException("Product ID must be a positive integer");
        }

        String actor = authentication != null ? authentication.getName() : "unknown";
        log.info("AUDIT: Admin '{}' manually triggered product cache eviction for productId={}", actor, id);

        CacheEvictionResult result = this.productCacheService.evictProductByAdmin(id);
        return switch (result) {
            case EVICTED -> ResponseEntity.ok(SuccessResponse.of(Map.of(
                    "productId", id,
                    "status", result.name(),
                    "evictedKeys", ProductCacheKeys.productKeys(id)
            )));
            case SKIPPED_DISABLED -> ResponseEntity.ok(SuccessResponse.of(Map.of(
                    "productId", id,
                    "status", result.name(),
                    "evictedKeys", List.of()
            )));
            case SKIPPED_CIRCUIT_BREAKER -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(ErrorResponse.of(
                            ErrorCode.SERVICE_UNAVAILABLE,
                            "cache",
                            "Product cache eviction skipped because Redis circuit breaker is OPEN"
                    ));
            case ERROR -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(ErrorResponse.of(
                            ErrorCode.SERVICE_UNAVAILABLE,
                            "cache",
                            "Product cache eviction failed due to Redis error"
                    ));
        };
    }

    @GetMapping("/status")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<SuccessResponse<Map<String, Object>>> getCacheStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("circuitBreakerState", this.circuitBreaker.getState().name());
        status.put("circuitBreakerConsecutiveFailures", this.circuitBreaker.getConsecutiveFailures());
        status.put("bulkheadMaxPermits", this.dbBulkhead.getMaxPermits());
        status.put("bulkheadAvailablePermits", this.dbBulkhead.getAvailablePermits());
        status.put("bulkheadInFlight", this.dbBulkhead.getInFlightCount());
        status.put("singleFlightInFlight", this.productCacheService.getSingleFlightInFlightCount());
        status.put("cacheEnabled", this.properties.isEnabled());
        status.put("rateLimitEnabled", this.properties.isRateLimitEnabled());
        return ResponseEntity.ok(SuccessResponse.of(status));
    }
}
