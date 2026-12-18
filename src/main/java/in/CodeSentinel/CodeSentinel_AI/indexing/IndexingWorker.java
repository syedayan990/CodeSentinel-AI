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
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
public class IndexingWorker {

    private static final Logger log =
            LoggerFactory.getLogger(IndexingWorker.class);

    private final IndexingQueue queue;
    private final IndexingService indexingService;
    private final RepoIndexer indexer;

    private volatile boolean running = true;
    private Thread thread;

    public IndexingWorker(
            IndexingQueue queue,
            IndexingService indexingService,
            RepoIndexer indexer
    ) {
        this.queue = queue;
        this.indexingService = indexingService;
        this.indexer = indexer;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {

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

    @PreDestroy
    public void stop() {

        running = false;

        if (thread != null) {
            thread.interrupt();
        }
    }
}
