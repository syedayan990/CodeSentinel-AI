//
//package in.CodeSentinel.CodeSentinel_AI.indexing;
//
//import jakarta.annotation.PreDestroy;
//
//import org.slf4j.Logger;
//import org.slf4j.LoggerFactory;
//import org.springframework.boot.context.event.ApplicationReadyEvent;
//import org.springframework.context.event.EventListener;
//import org.springframework.stereotype.Component;
//
//import java.time.Duration;
//
//@Component
//public class IndexingWorker {
//
//    private static final Logger log =
//            LoggerFactory.getLogger(IndexingWorker.class);
//
//    private final IndexingQueue queue;
//    private final IndexingService indexingService;
//    private final RepoIndexer indexer;
//
//    private volatile boolean running = true;
//    private Thread thread;
//
//    public IndexingWorker(
//            IndexingQueue queue,
//            IndexingService indexingService,
//            RepoIndexer indexer
//    ) {
//        this.queue = queue;
//        this.indexingService = indexingService;
//        this.indexer = indexer;
//    }
//
//    @EventListener(ApplicationReadyEvent.class)
//    public void start() {
//
//        int requeuedJobs =
//                indexingService.requeueInterruptedJobs();
//
//        int requeuedMessages =
//                queue.requeueInFlight();
//
//        if (requeuedJobs > 0 || requeuedMessages > 0) {
//
//            log.warn(
//                    "Recovered after restart: {} interrupted jobs, {} in-flight queue messages",
//                    requeuedJobs,
//                    requeuedMessages
//            );
//        }
//
//        thread = Thread.ofVirtual()
//                .name("indexing-worker")
//                .start(this::loop);
//
//        log.info("Indexing worker started");
//    }
//
//    private void loop() {
//
//        while (running) {
//
//            try {
//
//                queue.take(Duration.ofSeconds(5))
//                        .ifPresent(jobId -> {
//
//                            boolean completedNormally = false;
//
//                            try {
//                                indexer.index(jobId);
//                                completedNormally = true;
//
//                            } finally {
//
//                                if (completedNormally) {
//                                    queue.ack(jobId);
//                                } else {
//                                    log.error(
//                                            "Job {} failed unexpectedly; keeping message in processing for recovery",
//                                            jobId
//                                    );
//                                }
//                            }
//                        });
//
//            } catch (Exception e) {
//
//                if (!running) {
//                    break;
//                }
//
//                log.error(
//                        "Indexing worker error",
//                        e
//                );
//
//                try {
//                    Thread.sleep(2000);
//
//                } catch (InterruptedException ie) {
//
//                    Thread.currentThread().interrupt();
//                    break;
//                }
//            }
//        }
//
//        log.info("Indexing worker stopped");
//    }
//
//    @PreDestroy
//    public void stop() {
//
//        running = false;
//
//        if (thread != null) {
//            thread.interrupt();
//        }
//    }
//}

package in.CodeSentinel.CodeSentinel_AI.indexing;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Polls the Redis indexing queue on one virtual thread.
 *
 * <p>Started once the application is ready. Registered as a {@link SmartLifecycle}
 * with a high phase so the context stops it (and waits for it) <em>before</em> the
 * Redis connection factory (phase 0) is stopped; previously the loop kept polling a
 * stopped factory during shutdown and while Spring test contexts were paused.
 */
@Component
public class IndexingWorker implements SmartLifecycle {

    private static final Logger log =
            LoggerFactory.getLogger(IndexingWorker.class);

    /** Stops before LettuceConnectionFactory (phase 0); higher phases stop first. */
    static final int PHASE = Integer.MAX_VALUE - 1000;

    private final IndexingQueue queue;
    private final IndexingService indexingService;
    private final RepoIndexer indexer;

    private volatile boolean running = true;
    private volatile Thread thread;

    public IndexingWorker(
            IndexingQueue queue,
            IndexingService indexingService,
            RepoIndexer indexer
    ) {
        this.queue = queue;
        this.indexingService = indexingService;
        this.indexer = indexer;
    }

    @Override
    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {

        Thread current = thread;
        if (current != null && current.isAlive()) {
            return;     // already running
        }
        running = true;

        // Step 1: Recover interrupted jobs from PostgreSQL.
        int requeuedJobs =
                indexingService.requeueInterruptedJobs();

        // Step 2: Move in-flight Redis messages back to the main queue.
        int requeuedMessages =
                queue.requeueInFlight();

        // Step 3: Reconcile PostgreSQL QUEUED jobs with both Redis lists.
        int reconciledJobs =
                queue.enqueueMissing(indexingService.findQueuedJobIds());

        if (requeuedJobs > 0
                || requeuedMessages > 0
                || reconciledJobs > 0) {

            log.warn(
                    "Recovered after restart: {} interrupted jobs, "
                            + "{} in-flight queue messages, "
                            + "{} queued jobs re-enqueued from database",
                    requeuedJobs,
                    requeuedMessages,
                    reconciledJobs
            );
        }

        thread = Thread.ofVirtual()
                .name("indexing-worker")
                .start(this::loop);

        log.info("Indexing worker started");
    }

    private void loop() {

        while (running) {

            try {

                queue.take(Duration.ofSeconds(5))
                        .ifPresent(jobId -> {

                            boolean completedNormally = false;

                            try {
                                indexer.index(jobId);
                                completedNormally = true;

                            } finally {

                                if (completedNormally) {
                                    queue.ack(jobId);
                                } else {
                                    log.error(
                                            "Job {} failed unexpectedly; "
                                                    + "keeping message in processing for recovery",
                                            jobId
                                    );
                                }
                            }
                        });

            } catch (Exception e) {

                if (!running) {
                    break;
                }

                log.error(
                        "Indexing worker error",
                        e
                );

                try {
                    Thread.sleep(2000);

                } catch (InterruptedException ie) {

                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        log.info("Indexing worker stopped");
    }

    /** Longest time shutdown waits for the worker to leave its current Redis call or job. */
    static final Duration STOP_TIMEOUT = Duration.ofSeconds(10);

    /**
     * Stops the loop and waits (bounded) for it to leave its current Redis call or
     * job. Called by the lifecycle before Redis stops, and again (as a no-op) on destroy.
     */
    @Override
    @PreDestroy
    public synchronized void stop() {

        running = false;

        Thread current = thread;
        if (current == null) {
            return;
        }

        current.interrupt();

        try {
            if (!current.join(STOP_TIMEOUT)) {
                log.warn("Indexing worker did not stop within {}s; continuing shutdown",
                        STOP_TIMEOUT.toSeconds());
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }

        thread = null;
    }

    @Override
    public boolean isRunning() {
        Thread current = thread;
        return current != null && current.isAlive();
    }

    /** Started by ApplicationReadyEvent (after startup recovery), not during refresh. */
    @Override
    public boolean isAutoStartup() {
        return false;
    }

    @Override
    public int getPhase() {
        return PHASE;
    }
}
