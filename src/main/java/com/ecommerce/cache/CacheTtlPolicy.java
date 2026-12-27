package com.ecommerce.cache;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Computes independent, jittered TTLs for product metadata, inventory stock, and negative-cache entries
 * to reduce synchronized expiration spikes (cache avalanche).
 */
@Component
public class CacheTtlPolicy {

    static final long MIN_TTL_MILLIS = 1000L;
    private static final double MAX_JITTER_RATIO = 0.90;

    private final ProductCacheProperties properties;
    private final DoubleSupplier unitRandomSupplier;

    @Autowired
    public CacheTtlPolicy(final ProductCacheProperties properties) {
        this(properties, () -> ThreadLocalRandom.current().nextDouble(-1.0, 1.0));
    }

    public CacheTtlPolicy(final ProductCacheProperties properties, final DoubleSupplier unitRandomSupplier) {
        this.properties = properties;
        this.unitRandomSupplier = unitRandomSupplier;
    }

    public long metaTtlMillis() {
        return applyJitter(this.properties.metaTtlMillis());
    }

    public long stockTtlMillis() {
        return applyJitter(this.properties.stockTtlMillis());
    }

    public long negativeTtlMillis() {
        return applyJitter(this.properties.negativeTtlMillis());
    }

    long applyJitter(final long baseMillis) {
        double ratio = Math.max(0.0, Math.min(MAX_JITTER_RATIO, this.properties.getTtlJitterRatio()));
        double sample = Math.max(-1.0, Math.min(1.0, this.unitRandomSupplier.getAsDouble()));
        long jittered = Math.round(baseMillis * (1.0 + sample * ratio));
        return Math.max(MIN_TTL_MILLIS, jittered);
    }
}
