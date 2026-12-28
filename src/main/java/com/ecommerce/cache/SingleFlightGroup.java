package com.ecommerce.cache;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import com.ecommerce.exception.SingleFlightTimeoutException;

import lombok.extern.slf4j.Slf4j;

/**
 * In-JVM, per-key request coalescer (Singleflight) to mitigate hot-key cache stampedes without
 * distributed locks or cross-key global synchronization.
 *
 * <p>Semantics:
 * <ul>
 *     <li>Atomic leader election via {@code ConcurrentHashMap.putIfAbsent(key, future)}.</li>
 *     <li>Conditional cleanup {@code inFlight.remove(key, future)} runs <em>before</em> completing
 *         or failing the future (with a safety {@code finally} guard) so new callers never join a
 *         finished or failed future and stale cleanups never remove a newer leader.</li>
 *     <li>Followers wait up to {@code waitTimeoutMillis}; on timeout or interruption they fail fast
 *         with {@link SingleFlightTimeoutException} (HTTP 503) without canceling the leader or
 *         hammering the backing database.</li>
 * </ul>
 *
 * @param <T> immutable result type safely shareable across leader and followers
 */
@Slf4j
public class SingleFlightGroup<T> {

    private final ConcurrentHashMap<String, CompletableFuture<T>> inFlight = new ConcurrentHashMap<>();
    private final long defaultWaitTimeoutMillis;
    private final Runnable onFollowerJoin;

    public SingleFlightGroup(final long defaultWaitTimeoutMillis) {
        this(defaultWaitTimeoutMillis, () -> { });
    }

    public SingleFlightGroup(final long defaultWaitTimeoutMillis, final Runnable onFollowerJoin) {
        this.defaultWaitTimeoutMillis = Math.max(1L, defaultWaitTimeoutMillis);
        this.onFollowerJoin = onFollowerJoin != null ? onFollowerJoin : () -> { };
    }

    public T execute(final String key, final Supplier<T> loader) {
        return execute(key, this.defaultWaitTimeoutMillis, loader);
    }

    public T execute(final String key, final long waitTimeoutMillis, final Supplier<T> loader) {
        CompletableFuture<T> newFuture = new CompletableFuture<>();
        CompletableFuture<T> existing = this.inFlight.putIfAbsent(key, newFuture);
        if (existing != null) {
            this.onFollowerJoin.run();
            return awaitFollower(key, existing, waitTimeoutMillis);
        }

        try {
            T result = loader.get();
            this.inFlight.remove(key, newFuture);
            newFuture.complete(result);
            return result;
        } catch (RuntimeException | Error ex) {
            this.inFlight.remove(key, newFuture);
            newFuture.completeExceptionally(ex);
            throw ex;
        } finally {
            this.inFlight.remove(key, newFuture);
        }
    }

    public int inFlightCount() {
        return this.inFlight.size();
    }

    private T awaitFollower(final String key, final CompletableFuture<T> future, final long waitTimeoutMillis) {
        long timeoutMs = Math.max(1L, waitTimeoutMillis);
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            log.warn("SingleFlight follower timed out after {}ms waiting for key '{}'", timeoutMs, key);
            throw new SingleFlightTimeoutException("Product data is temporarily busy, please retry");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("SingleFlight follower interrupted while waiting for key '{}'", key);
            throw new SingleFlightTimeoutException("Request was interrupted while waiting for product data");
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException runtimeEx) {
                throw runtimeEx;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("SingleFlight leader failed for key: " + key, cause);
        }
    }
}
