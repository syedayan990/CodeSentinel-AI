package io.github.syedayan990.codesentinel.webhook;

import io.github.syedayan990.codesentinel.indexing.IndexJob;
import io.github.syedayan990.codesentinel.indexing.IndexingService;
import io.github.syedayan990.codesentinel.repos.Repo;
import io.github.syedayan990.codesentinel.repos.RepoRepository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Retries pushes that arrived while their repository had an active
 * index job (DEFERRED), and deletes delivery rows older than the configured
 * webhook retention period.
 * <p>
 * Uses one daemon scheduler thread per application instance.
 */
@Component
public class DeferredWebhookSweeper implements SmartLifecycle {

    private static final Logger log =
            LoggerFactory.getLogger(DeferredWebhookSweeper.class);

    static final int BATCH = 50;

    private final WebhookDeliveryRepository deliveries;
    private final RepoRepository repos;
    private final IndexingService indexing;
    private final WebhookProperties props;

    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile ScheduledExecutorService scheduler;

    public DeferredWebhookSweeper(
            WebhookDeliveryRepository deliveries,
            RepoRepository repos,
            IndexingService indexing,
            WebhookProperties props
    ) {
        this.deliveries = deliveries;
        this.repos = repos;
        this.indexing = indexing;
        this.props = props;
    }

    /**
     * Processes one batch of deferred webhook deliveries.
     * <p>
     * Repositories that are still busy remain DEFERRED.
     * Repositories for which jobs were created are recorded as queued.
     * Deleted or no-longer-indexed repositories are removed from pending.
     * <p>
     * A failure for one repository does not prevent other repositories
     * or deliveries from being processed.
     *
     * @return number of newly created index jobs successfully recorded
     */
    public int sweepOnce() {

        int queued = 0;

        List<WebhookDeliveryRepository.Deferred> deferredDeliveries =
                deliveries.findDeferred(BATCH);

        for (WebhookDeliveryRepository.Deferred delivery : deferredDeliveries) {

            List<Long> stillPending = new ArrayList<>();
            List<Long> jobIds = new ArrayList<>();

            for (Long repoId : delivery.pendingRepoIds()) {

                if (repoId == null) {
                    continue;
                }

                try {

                    Optional<Repo> repoOptional = repos.findById(repoId);

                    // Repository was disconnected or deleted.
                    if (repoOptional.isEmpty()) {
                        continue;
                    }

                    Repo repo = repoOptional.get();

                    // No previous index exists; no incremental job can be started.
                    if (repo.getLastIndexedSha() == null) {
                        continue;
                    }

                    Optional<IndexJob> job =
                            indexing.startIncremental(repo);

                    if (job.isPresent()) {

                        jobIds.add(job.get().getId());

                    } else {

                        // An index job is still active.
                        stillPending.add(repoId);
                    }

                } catch (RuntimeException e) {

                    // Preserve this repository for the next retry.
                    stillPending.add(repoId);

                    log.warn(
                            "Deferred webhook retry failed for delivery {} and repository {}: {}",
                            delivery.deliveryId(),
                            repoId,
                            e.getClass().getSimpleName()
                    );
                }
            }

            try {

                deliveries.resolveDeferred(
                        delivery.deliveryId(),
                        stillPending,
                        jobIds
                );

                queued += jobIds.size();

            } catch (RuntimeException e) {

                // The delivery remains available for a later retry.
                log.warn(
                        "Could not resolve deferred webhook delivery {}: {}",
                        delivery.deliveryId(),
                        e.getClass().getSimpleName()
                );
            }
        }

        return queued;
    }

    /**
     * Performs scheduled deferred processing and retention cleanup.
     * <p>
     * These operations have separate error handling so that a failure
     * in one does not prevent the other from running.
     */
    private void tick() {

        try {

            int queuedJobs = sweepOnce();

            if (queuedJobs > 0) {
                log.info(
                        "Queued {} deferred webhook re-index job(s)",
                        queuedJobs
                );
            }

        } catch (RuntimeException e) {

            log.warn(
                    "Deferred webhook sweep failed: {}",
                    e.getClass().getSimpleName()
            );
        }

        try {

            int purged = deliveries.purgeOlderThan(
                    props.retention()
            );

            if (purged > 0) {
                log.info(
                        "Deleted {} old webhook delivery row(s)",
                        purged
                );
            }

        } catch (RuntimeException e) {

            log.warn(
                    "Webhook delivery retention cleanup failed: {}",
                    e.getClass().getSimpleName()
            );
        }
    }

    @Override
    public void start() {

        if (!running.compareAndSet(false, true)) {
            return;
        }

        ScheduledExecutorService executor =
                Executors.newSingleThreadScheduledExecutor(r -> {

                    Thread thread = new Thread(
                            r,
                            "webhook-sweeper"
                    );

                    thread.setDaemon(true);

                    return thread;
                });

        try {

            long intervalMillis =
                    props.deferredRetryInterval().toMillis();

            executor.scheduleWithFixedDelay(
                    this::tick,
                    intervalMillis,
                    intervalMillis,
                    TimeUnit.MILLISECONDS
            );

            scheduler = executor;

        } catch (RuntimeException e) {

            executor.shutdownNow();
            running.set(false);

            throw e;
        }
    }

    @Override
    public void stop() {

        if (!running.compareAndSet(true, false)) {
            return;
        }

        ScheduledExecutorService executor = scheduler;
        scheduler = null;

        if (executor != null) {

            executor.shutdown();

            try {

                if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }

            } catch (InterruptedException e) {

                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    /**
     * Stop the sweeper before lower-phase lifecycle components.
     */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 100;
    }
}