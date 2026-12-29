package com.ecommerce.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.ecommerce.exception.BulkheadFullException;

@DisplayName("CatalogDbBulkhead Unit Tests")
class CatalogDbBulkheadTest {

    @Test
    @DisplayName("Should reject excess concurrent DB loads with BulkheadFullException after wait timeout without invoking DB")
    void execute_WhenSaturated_ThrowsBulkheadFullWithoutCallingDb() throws Exception {
        CatalogDbBulkhead bulkhead = new CatalogDbBulkhead(true, 2, 50L);
        CountDownLatch twoPermitsHeld = new CountDownLatch(2);
        CountDownLatch releasePermits = new CountDownLatch(1);
        AtomicBoolean thirdDbCalled = new AtomicBoolean(false);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> holder1 = pool.submit(() -> bulkhead.execute(() -> {
                twoPermitsHeld.countDown();
                awaitLatch(releasePermits);
                return "db-1";
            }));
            Future<String> holder2 = pool.submit(() -> bulkhead.execute(() -> {
                twoPermitsHeld.countDown();
                awaitLatch(releasePermits);
                return "db-2";
            }));

            assertTrue(twoPermitsHeld.await(5, TimeUnit.SECONDS));
            assertEquals(2, bulkhead.getInFlightCount());
            assertEquals(0, bulkhead.getAvailablePermits());

            BulkheadFullException ex = assertThrows(BulkheadFullException.class, () ->
                    bulkhead.execute(() -> {
                        thirdDbCalled.set(true);
                        return "db-3";
                    }));

            assertEquals(1, ex.getRetryAfterSeconds());
            assertFalse(thirdDbCalled.get());

            releasePermits.countDown();
            assertEquals("db-1", holder1.get(5, TimeUnit.SECONDS));
            assertEquals("db-2", holder2.get(5, TimeUnit.SECONDS));
            assertEquals(0, bulkhead.getInFlightCount());
            assertEquals(2, bulkhead.getAvailablePermits());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Should always release permit in finally even when DB operation throws RuntimeException")
    void execute_WhenDbThrows_ReleasesPermitCleanly() {
        CatalogDbBulkhead bulkhead = new CatalogDbBulkhead(true, 1, 50L);

        assertThrows(IllegalStateException.class, () -> bulkhead.execute(() -> {
            throw new IllegalStateException("DB failure");
        }));

        assertEquals(0, bulkhead.getInFlightCount());
        assertEquals(1, bulkhead.getAvailablePermits());
        assertEquals("recovered", bulkhead.execute(() -> "recovered"));
    }

    @Test
    @DisplayName("Should restore interrupt flag and throw BulkheadFullException when interrupted while waiting")
    void execute_WhenInterruptedWaiting_RestoresInterruptFlagAndThrows() throws Exception {
        CatalogDbBulkhead bulkhead = new CatalogDbBulkhead(true, 1, 5000L);
        CountDownLatch holderEntered = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);
        CountDownLatch waiterStarted = new CountDownLatch(1);
        AtomicBoolean threwBulkheadFull = new AtomicBoolean(false);
        AtomicBoolean interruptRestored = new AtomicBoolean(false);

        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            Future<String> holder = pool.submit(() -> bulkhead.execute(() -> {
                holderEntered.countDown();
                awaitLatch(releaseHolder);
                return "ok";
            }));
            assertTrue(holderEntered.await(5, TimeUnit.SECONDS));

            Thread waiter = new Thread(() -> {
                waiterStarted.countDown();
                try {
                    bulkhead.execute(() -> "should-not-run");
                } catch (BulkheadFullException ex) {
                    threwBulkheadFull.set(true);
                    interruptRestored.set(Thread.currentThread().isInterrupted());
                }
            });
            waiter.start();
            assertTrue(waiterStarted.await(5, TimeUnit.SECONDS));
            waiter.interrupt();
            waiter.join(5000L);

            assertTrue(threwBulkheadFull.get());
            assertTrue(interruptRestored.get());

            releaseHolder.countDown();
            assertEquals("ok", holder.get(5, TimeUnit.SECONDS));
            assertEquals(1, bulkhead.getAvailablePermits());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Should execute directly without acquiring semaphore when bulkhead is disabled")
    void execute_WhenDisabled_BypassesSemaphore() {
        CatalogDbBulkhead bulkhead = new CatalogDbBulkhead(false, 1, 10L);
        assertEquals("direct", bulkhead.execute(() -> "direct"));
        assertEquals(1, bulkhead.getAvailablePermits());
    }

    private void awaitLatch(final CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(ex);
        }
    }
}
