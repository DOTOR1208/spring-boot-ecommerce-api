package com.ecommerce.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CacheTtlPolicy Unit Tests")
class CacheTtlPolicyTest {

    @Test
    @DisplayName("Should apply exact -20%, 0%, and +20% deterministic jitter across meta, stock, and negative TTLs")
    void applyJitter_DeterministicSamples_MatchesExpectedBounds() {
        ProductCacheProperties props = new ProductCacheProperties();
        props.setMetaTtlSeconds(600L);
        props.setStockTtlSeconds(60L);
        props.setNegativeTtlSeconds(30L);
        props.setTtlJitterRatio(0.20);

        CacheTtlPolicy minPolicy = new CacheTtlPolicy(props, () -> -1.0);
        CacheTtlPolicy midPolicy = new CacheTtlPolicy(props, () -> 0.0);
        CacheTtlPolicy maxPolicy = new CacheTtlPolicy(props, () -> 1.0);

        assertEquals(480_000L, minPolicy.metaTtlMillis());
        assertEquals(600_000L, midPolicy.metaTtlMillis());
        assertEquals(720_000L, maxPolicy.metaTtlMillis());

        assertEquals(48_000L, minPolicy.stockTtlMillis());
        assertEquals(60_000L, midPolicy.stockTtlMillis());
        assertEquals(72_000L, maxPolicy.stockTtlMillis());

        assertEquals(24_000L, minPolicy.negativeTtlMillis());
        assertEquals(30_000L, midPolicy.negativeTtlMillis());
        assertEquals(36_000L, maxPolicy.negativeTtlMillis());
    }

    @Test
    @DisplayName("Should clamp minimum TTL to 1000ms and cap excessive jitter ratio at 0.90")
    void applyJitter_ExtremeValues_ClampsSafely() {
        ProductCacheProperties props = new ProductCacheProperties();
        props.setNegativeTtlSeconds(1L);
        props.setTtlJitterRatio(2.5); // should clamp to 0.90

        CacheTtlPolicy minPolicy = new CacheTtlPolicy(props, () -> -1.0);
        assertEquals(CacheTtlPolicy.MIN_TTL_MILLIS, minPolicy.negativeTtlMillis());

        props.setNegativeTtlSeconds(100L);
        CacheTtlPolicy cappedMaxPolicy = new CacheTtlPolicy(props, () -> 1.0);
        assertEquals(190_000L, cappedMaxPolicy.negativeTtlMillis());
    }

    @Test
    @DisplayName("Should return exact base TTL when jitter ratio is 0")
    void applyJitter_ZeroRatio_ReturnsExactBaseTtl() {
        ProductCacheProperties props = new ProductCacheProperties();
        props.setStockTtlSeconds(60L);
        props.setTtlJitterRatio(0.0);

        CacheTtlPolicy policy = new CacheTtlPolicy(props, () -> 1.0);
        assertEquals(60_000L, policy.stockTtlMillis());
    }
}
