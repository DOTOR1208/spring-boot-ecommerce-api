package com.ecommerce.cache;

/**
 * Actual outcome of a cache eviction request so operational callers (e.g. Admin Evict API and metrics)
 * never report a false success when the Redis circuit breaker short-circuits or Redis fails.
 */
public enum CacheEvictionResult {
    EVICTED,
    SKIPPED_CIRCUIT_BREAKER,
    SKIPPED_DISABLED,
    ERROR
}
