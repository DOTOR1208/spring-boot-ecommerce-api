package com.ecommerce.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.ecommerce.exception.ProductNotFoundException;
import com.ecommerce.exception.SingleFlightTimeoutException;

@DisplayName("SingleFlightGroup Unit Tests")
class SingleFlightGroupTest {

    @Test
    @DisplayName("Should coalesce 20 concurrent requests for the same key into exactly 1 loader execution")
    void execute_20ConcurrentThreadsSameKey_InvokesLoaderExactlyOnce() throws Exception {
        int threads = 20;
        CountDownLatch allFollowersJoined = new CountDownLatch(threads - 1);
        SingleFlightGroup<String> group = new SingleFlightGroup<>(5000L, allFollowersJoined::countDown);
        CyclicBarrier startBarrier = new CyclicBarrier(threads);
        CountDownLatch leaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLeader = new CountDownLatch(1);
        AtomicInteger loaderCalls = new AtomicInteger(0);

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    startBarrier.await(5, TimeUnit.SECONDS);
                    return group.execute("product:v1:100", () -> {
                        loaderCalls.incrementAndGet();
                        leaderEntered.countDown();
                        awaitLatch(releaseLeader);
                        return "payload-100";
                    });
                }));
            }

            assertTrue(leaderEntered.await(5, TimeUnit.SECONDS));
            assertTrue(allFollowersJoined.await(5, TimeUnit.SECONDS));
            releaseLeader.countDown();

            for (Future<String> future : futures) {
                assertEquals("payload-100", future.get(5, TimeUnit.SECONDS));
            }
            assertEquals(1, loaderCalls.get());
            assertEquals(0, group.inFlightCount());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Should isolate keys so a slow load on key A never blocks key B")
    void execute_DifferentKeys_RunConcurrentlyWithoutBlockingEachOther() throws Exception {
        SingleFlightGroup<String> group = new SingleFlightGroup<>(5000L);
        CountDownLatch keyAEntered = new CountDownLatch(1);
        CountDownLatch releaseKeyA = new CountDownLatch(1);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> futureA = pool.submit(() -> group.execute("product:v1:1", () -> {
                keyAEntered.countDown();
                awaitLatch(releaseKeyA);
                return "value-1";
            }));

            assertTrue(keyAEntered.await(5, TimeUnit.SECONDS));

            // Key B must complete immediately even while Key A is still blocked
            String resultB = group.execute("product:v1:2", () -> "value-2");
            assertEquals("value-2", resultB);
            assertEquals(1, group.inFlightCount());

            releaseKeyA.countDown();
            assertEquals("value-1", futureA.get(5, TimeUnit.SECONDS));
            assertEquals(0, group.inFlightCount());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Should unwrap and propagate domain ProductNotFoundException to all followers and clean map")
    void execute_LeaderThrowsDomainException_PropagatesToFollowersAndCleansMap() throws Exception {
        CountDownLatch allFollowersJoined = new CountDownLatch(3);
        SingleFlightGroup<String> group = new SingleFlightGroup<>(5000L, allFollowersJoined::countDown);
        CountDownLatch leaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLeader = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger(0);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            Future<String> leaderFuture = pool.submit(() -> group.execute("product:v1:999", () -> {
                calls.incrementAndGet();
                leaderEntered.countDown();
                awaitLatch(releaseLeader);
                throw new ProductNotFoundException("Product not found with id: 999");
            }));

            assertTrue(leaderEntered.await(5, TimeUnit.SECONDS));

            List<Future<Throwable>> followerErrors = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                followerErrors.add(pool.submit((Callable<Throwable>) () -> {
                    try {
                        group.execute("product:v1:999", () -> "should-not-run");
                        return null;
                    } catch (Throwable t) {
                        return t;
                    }
                }));
            }

            assertTrue(allFollowersJoined.await(5, TimeUnit.SECONDS));
            releaseLeader.countDown();

            Throwable leaderEx = assertThrows(Exception.class, () -> leaderFuture.get(5, TimeUnit.SECONDS));
            assertTrue(leaderEx.getCause() instanceof ProductNotFoundException);

            for (Future<Throwable> followerError : followerErrors) {
                Throwable thrown = followerError.get(5, TimeUnit.SECONDS);
                assertTrue(thrown instanceof ProductNotFoundException,
                        "Expected ProductNotFoundException but got " + thrown);
            }
            assertEquals(1, calls.get());
            assertEquals(0, group.inFlightCount());

            // Subsequent call after cleanup must be able to execute cleanly
            assertEquals("recovered", group.execute("product:v1:999", () -> "recovered"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Should propagate RuntimeException cleanly and allow next request to recover")
    void execute_LeaderThrowsRuntimeException_PropagatesAndAllowsRecovery() {
        SingleFlightGroup<String> group = new SingleFlightGroup<>(5000L);

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> group.execute("product:v1:50", () -> {
                    throw new IllegalStateException("DB transient failure");
                }));

        assertEquals("DB transient failure", thrown.getMessage());
        assertEquals(0, group.inFlightCount());
        assertEquals("ok", group.execute("product:v1:50", () -> "ok"));
    }

    @Test
    @DisplayName("Should fail fast with SingleFlightTimeoutException when follower exceeds wait budget without canceling leader")
    void execute_FollowerTimesOut_ThrowsTimeoutWithoutCancelingLeader() throws Exception {
        SingleFlightGroup<String> group = new SingleFlightGroup<>(50L);
        CountDownLatch leaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLeader = new CountDownLatch(1);
        AtomicBoolean leaderCompleted = new AtomicBoolean(false);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> leaderFuture = pool.submit(() -> group.execute("product:v1:77", () -> {
                leaderEntered.countDown();
                awaitLatch(releaseLeader);
                leaderCompleted.set(true);
                return "leader-finished";
            }));

            assertTrue(leaderEntered.await(5, TimeUnit.SECONDS));

            // Follower waits at most 50ms and fails fast with 503 SingleFlightTimeoutException
            assertThrows(SingleFlightTimeoutException.class,
                    () -> group.execute("product:v1:77", 50L, () -> "should-not-run"));

            // Leader must NOT have been canceled and finishes cleanly once released
            assertEquals(1, group.inFlightCount());
            releaseLeader.countDown();
            assertEquals("leader-finished", leaderFuture.get(5, TimeUnit.SECONDS));
            assertTrue(leaderCompleted.get());
            assertEquals(0, group.inFlightCount());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Should restore thread interrupt flag and throw SingleFlightTimeoutException when follower is interrupted")
    void execute_FollowerInterrupted_RestoresInterruptFlagAndThrows() throws Exception {
        CountDownLatch followerJoined = new CountDownLatch(1);
        SingleFlightGroup<String> group = new SingleFlightGroup<>(5000L, followerJoined::countDown);
        CountDownLatch leaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLeader = new CountDownLatch(1);
        AtomicBoolean interruptFlagRestored = new AtomicBoolean(false);
        AtomicBoolean threwTimeoutException = new AtomicBoolean(false);

        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            Future<String> leaderFuture = pool.submit(() -> group.execute("product:v1:88", () -> {
                leaderEntered.countDown();
                awaitLatch(releaseLeader);
                return "done";
            }));
            assertTrue(leaderEntered.await(5, TimeUnit.SECONDS));

            Thread followerThread = new Thread(() -> {
                try {
                    group.execute("product:v1:88", () -> "should-not-run");
                } catch (SingleFlightTimeoutException ex) {
                    threwTimeoutException.set(true);
                    interruptFlagRestored.set(Thread.currentThread().isInterrupted());
                }
            });
            followerThread.start();
            assertTrue(followerJoined.await(5, TimeUnit.SECONDS));
            followerThread.interrupt();
            followerThread.join(5000L);

            assertTrue(threwTimeoutException.get());
            assertTrue(interruptFlagRestored.get());

            releaseLeader.countDown();
            assertEquals("done", leaderFuture.get(5, TimeUnit.SECONDS));
            assertEquals(0, group.inFlightCount());
        } finally {
            pool.shutdownNow();
        }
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
