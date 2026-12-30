package com.ecommerce.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "app.cache.product")
public class ProductCacheProperties {

    private boolean enabled = true;

    private long metaTtlSeconds = 600L;

    private long stockTtlSeconds = 60L;

    private long negativeTtlSeconds = 30L;

    private double ttlJitterRatio = 0.20;

    private long singleFlightTimeoutMs = 5000L;

    private boolean circuitBreakerEnabled = true;

    private int circuitBreakerFailureThreshold = 5;

    private long circuitBreakerOpenDurationMs = 15_000L;

    private long circuitBreakerOpenJitterMs = 3_000L;

    private boolean bulkheadEnabled = true;

    private int bulkheadMaxConcurrentLoads = 10;

    private long bulkheadAcquireTimeoutMs = 200L;

    private boolean rateLimitEnabled = true;

    private long rateLimitMaxRequests = 200L;

    private long rateLimitWindowSeconds = 60L;

    private boolean rateLimitTrustProxyHeaders = false;

    public long metaTtlMillis() {
        return Math.max(1L, this.metaTtlSeconds) * 1000L;
    }

    public long stockTtlMillis() {
        return Math.max(1L, this.stockTtlSeconds) * 1000L;
    }

    public long negativeTtlMillis() {
        return Math.max(1L, this.negativeTtlSeconds) * 1000L;
    }
}
