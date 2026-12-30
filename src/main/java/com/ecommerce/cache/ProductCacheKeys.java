package com.ecommerce.cache;

import java.util.List;

/**
 * Cache key builder for product metadata and inventory stock.
 *
 * <p>Keys include an explicit schema version ({@code v1}) for safe forward DTO evolution
 * and a Redis Cluster hash-tag ({@code {id}}) so metadata and stock keys for the same
 * product always map to the same hash slot and support single-product {@code MGET}/{@code UNLINK}.
 */
public final class ProductCacheKeys {

    public static final String SCHEMA_VERSION = "v1";
    private static final String PREFIX = "cache:product:" + SCHEMA_VERSION + ":{";

    private ProductCacheKeys() {
    }

    public static String metaKey(final Integer productId) {
        return PREFIX + productId + "}:meta";
    }

    public static String stockKey(final Integer productId) {
        return PREFIX + productId + "}:stock";
    }

    public static List<String> productKeys(final Integer productId) {
        return List.of(metaKey(productId), stockKey(productId));
    }

    /**
     * Coordination identity for in-JVM SingleFlight coalescing.
     *
     * <p>Scoped by domain and schema version. Product detail responses are currently public and
     * request-context agnostic; if multi-tenant or user-specific pricing is added later, the
     * relevant discriminator must be included in this key.
     */
    public static String singleFlightKey(final Integer productId) {
        return "product:" + SCHEMA_VERSION + ":" + productId;
    }

    /**
     * Fixed-window rate-limit counter key for public product catalog requests.
     */
    public static String rateLimitKey(final String clientKey) {
        return "ratelimit:product:" + SCHEMA_VERSION + ":" + clientKey;
    }
}
