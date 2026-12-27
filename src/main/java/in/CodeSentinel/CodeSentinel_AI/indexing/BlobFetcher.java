package in.CodeSentinel.CodeSentinel_AI.indexing;

import in.CodeSentinel.CodeSentinel_AI.github.BinaryBlobException;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Phase J3: fetches file contents with at most {@code concurrency} requests in flight (virtual threads + a
 * semaphore) and hands the results to the caller IN THE INPUT ORDER, on the caller's thread. So the cap, the chunk
 * order and progress updates stay exactly as with one-at-a-time fetching. Fetches run on worker threads: the fetch
 * function must not depend on the SecurityContext (GitHubClient resolves the token by explicit user id).
 *
 * <p>The first failure (in input order) stops the job: remaining fetches are cancelled and the original exception is
 * rethrown unchanged (so its safe code/message reaches the job). A binary file is not a failure: it is handed over
 * as {@link Fetched#binary()}.
 */
final class BlobFetcher {

    /** One fetched file: its text, or binary (no text). */
    record Fetched(String text, boolean binary) {
    }

    private BlobFetcher() {
    }

    static <F> void fetchInOrder(List<F> files, int concurrency, Function<F, String> fetch,
                                 BiConsumer<F, Fetched> consumer) {
        if (files.isEmpty()) {
            return;
        }
        Semaphore permits = new Semaphore(Math.max(1, concurrency));
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<Future<Fetched>> futures = new ArrayList<>(files.size());
            for (F file : files) {
                futures.add(pool.submit(() -> {
                    permits.acquire();
                    try {
                        return new Fetched(fetch.apply(file), false);
                    } catch (BinaryBlobException binary) {
                        return new Fetched(null, true);
                    } finally {
                        permits.release();
                    }
                }));
            }
            for (int i = 0; i < files.size(); i++) {
                consumer.accept(files.get(i), await(futures.get(i)));
            }
        } finally {
            pool.shutdownNow();     // cancels what is left after a failure; nothing is left on success
        }
    }

    private static Fetched await(Future<Fetched> future) {
        try {
            return future.get();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Indexing interrupted", ie);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new IllegalStateException("Fetch failed", cause);
        }
    }
}
