package in.CodeSentinel.CodeSentinel_AI.optimize;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

/**
 * Part 10: bounded background execution for the lexical retrieval queries (keyword + identifier SQL), so they
 * overlap with the question-embedding call.
 *
 * <p>Pool-starvation safety, by construction:
 * <ul>
 *   <li>At most {@code max-concurrent-queries} background queries run at once in the whole application (one
 *       semaphore). A query that cannot get a slot IMMEDIATELY is not queued: it runs on the request thread when
 *       its result is needed, exactly like the sequential path.</li>
 *   <li>The request thread waits for a background query ({@link Prefetch#await()}) only while it holds NO pooled
 *       connection (HybridRetriever awaits before its read-only transaction starts), so no thread ever holds a
 *       connection while waiting for another one.</li>
 *   <li>At startup the slot count must be at most the connection-pool size minus 2, so request threads always find
 *       connections the background queries cannot take.</li>
 * </ul>
 * Virtual threads carry the queries; there is no thread pool to size.
 */
@Component
public class ParallelRetrieval {

    private final Semaphore slots;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    @Autowired
    public ParallelRetrieval(OptimizationProperties props, ObjectProvider<DataSource> dataSource) {
        int max = props.parallelRetrieval().maxConcurrentQueries();
        if (props.parallelRetrievalOn() && dataSource.getIfAvailable() instanceof HikariDataSource hikari) {
            int pool = hikari.getMaximumPoolSize();
            if (max > pool - 2) {
                throw new IllegalStateException("app.optimization.parallel-retrieval.max-concurrent-queries (" + max
                        + ") must be at most the connection-pool size minus 2 (" + (pool - 2) + ").");
            }
        }
        this.slots = new Semaphore(max, true);
    }

    /** For tests: {@code max} concurrent background queries, no pool check. */
    public ParallelRetrieval(int max) {
        this.slots = new Semaphore(max, true);
    }

    /** Starts {@code query} in the background when a slot is free right now; otherwise it runs on {@link Prefetch#await()}. */
    public <T> Prefetch<T> start(Supplier<T> query) {
        if (!slots.tryAcquire()) {
            return new Prefetch<>(null, query);
        }
        CompletableFuture<T> future;
        try {
            future = CompletableFuture.supplyAsync(() -> {
                try {
                    return query.get();
                } finally {
                    slots.release();
                }
            }, executor);
        } catch (RuntimeException e) {   // executor rejected (shutting down): the slot was never used
            slots.release();
            return new Prefetch<>(null, query);
        }
        return new Prefetch<>(future, query);
    }

    /** Free slots now (for tests and diagnostics). */
    public int availableSlots() {
        return slots.availablePermits();
    }

    @PreDestroy
    void shutdown() {
        executor.shutdown();
    }

    /** One query's result: running in the background, or deferred to the caller. */
    public static final class Prefetch<T> {
        private final CompletableFuture<T> future;
        private final Supplier<T> query;

        private Prefetch(CompletableFuture<T> future, Supplier<T> query) {
            this.future = future;
            this.query = query;
        }

        /** An already-known result. */
        public static <T> Prefetch<T> done(T value) {
            return new Prefetch<>(CompletableFuture.completedFuture(value), () -> value);
        }

        /** True when the query got a background slot. */
        public boolean inBackground() {
            return future != null;
        }

        /**
         * The result: the background query's (its exception rethrown unchanged), or the query run now on this
         * thread when it never got a slot. Must be called while holding no pooled connection.
         */
        public T await() {
            if (future == null) {
                return query.get();
            }
            try {
                return future.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for retrieval.", e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof CompletionException ce && ce.getCause() != null) {
                    cause = ce.getCause();
                }
                if (cause instanceof RuntimeException r) {
                    throw r;
                }
                if (cause instanceof Error err) {
                    throw err;
                }
                throw new IllegalStateException(cause);
            }
        }

        /** Not needed any more; a running query finishes on its own and frees its slot. */
        public void cancel() {
            if (future != null) {
                future.cancel(false);
            }
        }
    }
}
