package com.ecommerce.cache;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.ecommerce.exception.BulkheadFullException;

import lombok.extern.slf4j.Slf4j;

/**
 * In-JVM semaphore bulkhead limiting concurrent catalog cache-miss DB loads so multi-key cold misses
 * cannot consume the entire HikariCP connection pool, preserving capacity headroom for higher-priority
 * transactional workloads (Checkout, Cart, Auth).
 *
 * <p>Note: This bounds concurrent catalog DB operations rather than hard-reserving dedicated HikariCP
 * connections. Always invoked <em>inside</em> the SingleFlight leader right around {@code ProductReadStore}
 * so cache hits take 0 permits and N coalesced requests for the same product take only 1 permit.
 */
@Slf4j
@Component
public class CatalogDbBulkhead {

    private static final int DEFAULT_RETRY_AFTER_SECONDS = 1;

    private final boolean enabled;
    private final int maxPermits;
    private final long acquireTimeoutMillis;
    private final Semaphore semaphore;

    @Autowired
    public CatalogDbBulkhead(final ProductCacheProperties properties) {
        this(
                properties.isBulkheadEnabled(),
                properties.getBulkheadMaxConcurrentLoads(),
                properties.getBulkheadAcquireTimeoutMs()
        );
    }

    public CatalogDbBulkhead(final boolean enabled, final int maxPermits, final long acquireTimeoutMillis) {
        this.enabled = enabled;
        this.maxPermits = Math.max(1, maxPermits);
        this.acquireTimeoutMillis = Math.max(1L, acquireTimeoutMillis);
        this.semaphore = new Semaphore(this.maxPermits, true);
    }

    public <T> T execute(final Supplier<T> dbOperation) {
        if (!this.enabled) {
            return dbOperation.get();
        }
        boolean acquired;
        try {
            acquired = this.semaphore.tryAcquire(this.acquireTimeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("Catalog DB bulkhead wait interrupted");
            throw new BulkheadFullException(
                    "Catalog request was interrupted while waiting for database capacity",
                    DEFAULT_RETRY_AFTER_SECONDS
            );
        }

        if (!acquired) {
            log.warn("Catalog DB bulkhead saturated (maxPermits={}, waitMs={}) — shedding load with 503",
                    this.maxPermits, this.acquireTimeoutMillis);
            throw new BulkheadFullException(
                    "Catalog service is under heavy load, please retry shortly",
                    DEFAULT_RETRY_AFTER_SECONDS
            );
        }

        try {
            return dbOperation.get();
        } finally {
            this.semaphore.release();
        }
    }

    public int getMaxPermits() {
        return this.maxPermits;
    }

    public int getAvailablePermits() {
        return this.semaphore.availablePermits();
    }

    public int getInFlightCount() {
        return this.maxPermits - this.semaphore.availablePermits();
    }
}
