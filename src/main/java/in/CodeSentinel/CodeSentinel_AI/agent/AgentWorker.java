package in.CodeSentinel.CodeSentinel_AI.agent;

import in.CodeSentinel.CodeSentinel_AI.action.AgentActionDrafter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Executes review and action-agent runs on a bounded pool while preserving multi-instance
 * worker ownership.
 *
 * <p><b>Ownership.</b> A task first claims its run (QUEUED -> RUNNING with this worker's id and
 * a lease) in one conditional UPDATE. A task whose claim fails does nothing. While the review
 * or action draft is running, a separate scheduler thread renews the lease, so renewal never
 * waits behind a slow GitHub or model request. If renewal proves that the run is no longer ours,
 * or database connectivity is unavailable until the lease must have expired, the run is told
 * to stop and this worker does not write a result. Final state is written only by the owner.
 * No database transaction is held open during network calls.
 *
 * <p><b>Recovery</b> runs on every instance at the configured recovery interval:
 * <ul>
 *   <li>RUNNING runs whose lease expired are finalized as failed/worker-lost and their STARTED
 *       steps are interrupted by the repository recovery operation. They are not re-executed.</li>
 *   <li>Old QUEUED runs are offered to this instance's pool; the atomic claim decides which
 *       instance executes each run.</li>
 *   <li>QUEUED runs older than the configured queue timeout are expired.</li>
 * </ul>
 * There is no startup operation that fails every active run because another instance may own it.
 *
 * <p><b>Rejection.</b> {@link #submit(UUID)} throws {@link RejectedExecutionException} when the
 * pool and queue are full. Nothing has been claimed, so the caller can mark the still-QUEUED run
 * as busy.
 *
 * <p><b>Shutdown.</b> No new claims or recovery are started. Active review/action work is asked
 * to stop and awaited up to {@code shutdownWait}. Queued tasks are dropped without being claimed,
 * so their runs remain QUEUED for another instance. Work that does not stop in time retains its
 * lease until it expires and is recovered.
 */
@Component
public class AgentWorker implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(AgentWorker.class);
    static final int RECOVERY_BATCH = 20;

    /**
     * Per-run signals shared by the reviewer/action drafter, lease renewal and shutdown.
     */
    static final class RunHandle implements AgentReviewer.RunControl {
        final AtomicBoolean lost = new AtomicBoolean();
        final AtomicBoolean stop = new AtomicBoolean();
        volatile long lastRenewedNanos = System.nanoTime();
        volatile ScheduledFuture<?> renewal;

        @Override
        public boolean ownershipLost() {
            return lost.get();
        }

        @Override
        public boolean stopRequested() {
            return stop.get();
        }
    }

    private final AgentRunRepository runs;
    private final AgentReviewer reviewer;
    /**
     * Executes ACTION runs; null when no drafter bean exists yet or in review-only tests. ACTION runs are then
     * failed safely, never executed as reviews.
     */
    private final AgentActionDrafter drafter;
    private final AgentWorkerProperties props;
    private final String workerId;
    private final ThreadPoolExecutor pool;
    private final ScheduledExecutorService scheduler;
    private final Map<UUID, RunHandle> active = new ConcurrentHashMap<>();
    private final Set<UUID> pending = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile ScheduledFuture<?> recovery;

    @Autowired
    public AgentWorker(AgentRunRepository runs,
                       AgentReviewer reviewer,
                       AgentWorkerProperties props,
                       Optional<AgentActionDrafter> drafter) {
        // Optional: the application starts even before a drafter implementation is registered
        this(runs, reviewer, props, defaultWorkerId(), drafter.orElse(null));
    }

    /**
     * Review-only constructor retained for existing unit tests.
     */
    AgentWorker(AgentRunRepository runs,
                AgentReviewer reviewer,
                AgentWorkerProperties props,
                String workerId) {
        this(runs, reviewer, props, workerId, null);
    }

    AgentWorker(AgentRunRepository runs,
                AgentReviewer reviewer,
                AgentWorkerProperties props,
                String workerId,
                AgentActionDrafter drafter) {
        this.runs = runs;
        this.reviewer = reviewer;
        this.drafter = drafter;
        this.props = props;
        this.workerId = workerId;

        AtomicInteger n = new AtomicInteger();
        this.pool = new ThreadPoolExecutor(
                props.threads(),
                props.threads(),
                0L,
                TimeUnit.MILLISECONDS,
                props.queueCapacity() == 0
                        ? new SynchronousQueue<>()
                        : new ArrayBlockingQueue<>(props.queueCapacity()),
                r -> daemon(r, "agent-run-" + n.incrementAndGet()),
                new ThreadPoolExecutor.AbortPolicy());
        this.scheduler = Executors.newScheduledThreadPool(
                2,
                r -> daemon(r, "agent-lease-" + n.incrementAndGet()));
    }

    static String defaultWorkerId() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "host";
        }

        String pid = String.valueOf(ManagementFactory.getRuntimeMXBean().getPid());
        String id = host.replaceAll("[^A-Za-z0-9.-]", "")
                + ":" + pid
                + ":" + UUID.randomUUID().toString().substring(0, 8);
        return id.length() > 100 ? id.substring(id.length() - 100) : id;
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    public String workerId() {
        return workerId;
    }

    // ------------------------------------------------------------------ submission

    /**
     * Queues a run for execution on this instance. Nothing is claimed until a pool thread picks
     * it up.
     *
     * @throws RejectedExecutionException when the pool/queue is full or the worker is stopping
     */
    public void submit(UUID runId) {
        if (!running.get()) {
            throw new RejectedExecutionException("agent worker is not running");
        }
        if (!pending.add(runId)) {
            return; // already queued on this instance
        }

        try {
            pool.execute(() -> {
                pending.remove(runId);
                execute(runId);
            });
        } catch (RejectedExecutionException e) {
            pending.remove(runId);
            throw e;
        }
    }

    /**
     * Claims and executes one run; does nothing when another worker claimed it first.
     */
    void execute(UUID runId) {
        if (!running.get()) {
            return; // shutting down: leave the run QUEUED for another instance
        }

        boolean claimed;
        try {
            claimed = runs.claimQueued(runId, workerId, props.leaseDuration(), reviewer.modelName());
        } catch (RuntimeException e) {
            log.warn("Agent run {} could not be claimed: {}", runId, e.getClass().getSimpleName());
            return;
        }
        if (!claimed) {
            return;
        }

        RunHandle handle = new RunHandle();
        active.put(runId, handle);
        if (!running.get()) {
            handle.stop.set(true);
        }

        long renewMillis = props.renewInterval().toMillis();
        handle.renewal = scheduler.scheduleWithFixedDelay(
                () -> renew(runId, handle),
                renewMillis,
                renewMillis,
                TimeUnit.MILLISECONDS);

        AgentReviewer.Outcome outcome;
        AgentRunRepository.RunRow claimedRun = null;
        AgentActionDrafter.Result drafted = null;

        try {
            Optional<AgentRunRepository.RunRow> run = runs.findRunForWorker(runId, workerId);
            if (run.isEmpty()) {
                outcome = AgentReviewer.Outcome.lost(0);
            } else {
                claimedRun = run.get();

                // A source review is present only for ACTION runs. Always look it up: an ACTION run
                // must never fall through to the review path.
                Optional<UUID> source = runs.findSourceRunId(runId);

                if (source.isPresent() && drafter == null) {
                    log.warn("Agent run {} is an ACTION run but no action drafter is available", runId);
                    outcome = AgentReviewer.Outcome.failed(AgentErrorCode.ACTION_FAILED, 0);
                } else if (source.isPresent()) {
                    drafted = drafter.draft(
                            claimedRun,
                            source.get(),
                            workerId,
                            handle);
                    outcome = drafted.outcome();
                } else {
                    outcome = reviewer.review(claimedRun, workerId, handle);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Agent run {} failed: {}", runId, e.getClass().getSimpleName());
            outcome = AgentReviewer.Outcome.failed(AgentErrorCode.INTERNAL_ERROR, 0);
        } finally {
            ScheduledFuture<?> r = handle.renewal;
            if (r != null) {
                r.cancel(false);
            }
        }

        try {
            if (outcome.ownershipLost() || handle.lost.get()) {
                log.warn("Agent run {} lost its lease; result not written", runId);
            } else if (drafted != null
                    && drafted.draft() != null
                    && outcome == drafted.outcome()
                    && outcome.status() == AgentRunStatus.WAITING_APPROVAL) {
                // Create the PENDING approval (with the draft's taint, Part 9) and move the run to
                // WAITING_APPROVAL in one owner-checked transaction. The outbox must not post before approval.
                if (!drafter.open(claimedRun, workerId, outcome.totalTokens(), drafted)) {
                    log.warn(
                            "Agent run {} was no longer owned when opening its approval; nothing written",
                            runId);
                }
            } else if (!runs.finishOwned(
                    runId,
                    workerId,
                    outcome.status(),
                    outcome.totalTokens(),
                    outcome.report(),
                    outcome.errorCode())) {
                log.warn("Agent run {} was no longer owned at finish; result not written", runId);
            }
        } catch (RuntimeException e) {
            log.warn("Agent run {} result could not be written: {}", runId, e.getClass().getSimpleName());
        } finally {
            active.remove(runId);
        }
    }

    void renew(UUID runId, RunHandle handle) {
        try {
            if (runs.renewLease(runId, workerId, props.leaseDuration())) {
                handle.lastRenewedNanos = System.nanoTime();
            } else {
                handle.lost.set(true);
            }
        } catch (RuntimeException e) {
            // If the database remains unavailable until the last known lease must have expired,
            // treat ownership as lost rather than writing after an uncertain lease.
            if (System.nanoTime() - handle.lastRenewedNanos >= props.leaseDuration().toNanos()) {
                handle.lost.set(true);
            }
        }

        if (handle.lost.get()) {
            ScheduledFuture<?> r = handle.renewal;
            if (r != null) {
                r.cancel(false);
            }
        }
    }

    // ------------------------------------------------------------------ recovery

    /**
     * One recovery pass (also called by tests).
     */
    void recover() {
        try {
            List<UUID> recovered = runs.recoverExpired(workerId, RECOVERY_BATCH);
            if (!recovered.isEmpty()) {
                log.warn("Recovered {} agent run(s) whose worker lease expired", recovered.size());
            }

            runs.expireQueued(props.queueTimeout());

            int free = Math.max(
                    0,
                    pool.getQueue().remainingCapacity()
                            + (pool.getMaximumPoolSize() - pool.getActiveCount())
                            - pending.size());
            if (free > 0) {
                for (UUID id : runs.findQueuedOlderThan(props.orphanAfter(), free)) {
                    try {
                        submit(id);
                    } catch (RejectedExecutionException e) {
                        break; // full: the run stays QUEUED and unclaimed
                    }
                }
            }
        } catch (RuntimeException e) {
            log.warn("Agent recovery pass failed: {}", e.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void start() {
        if (running.compareAndSet(false, true)) {
            long every = props.recoveryInterval().toMillis();
            recovery = scheduler.scheduleWithFixedDelay(this::recover, every, every, TimeUnit.MILLISECONDS);
        }
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }

        ScheduledFuture<?> r = recovery;
        if (r != null) {
            r.cancel(false);
        }

        active.values().forEach(h -> h.stop.set(true));
        pool.shutdown();

        List<Runnable> dropped = pool.getQueue().isEmpty()
                ? List.of()
                : List.copyOf(pool.getQueue());
        dropped.forEach(pool::remove); // never started: their runs stay QUEUED and unclaimed
        pending.clear();

        try {
            if (!pool.awaitTermination(props.shutdownWait().toMillis(), TimeUnit.MILLISECONDS)) {
                log.warn("Agent runs still executing at shutdown; their leases will expire and be recovered");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        scheduler.shutdownNow();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    /**
     * Stops before ordinary beans (and the DataSource) so final writes can still happen.
     */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 100;
    }

    /**
     * Phase K: a user cancelled this run. If it executes on THIS instance it stops before its next step at once;
     * on another instance its next lease renewal fails (the run is no longer RUNNING), which stops it the same way.
     * Its result can never be written: the final update only matches a RUNNING run.
     */
    public void requestStop(UUID runId) {
        RunHandle handle = active.get(runId);
        if (handle != null) {
            handle.stop.set(true);
            handle.lost.set(true);
        }
    }

    // ------------------------------------------------------------------ test hooks

    int activeRuns() {
        return active.size();
    }

    ThreadPoolExecutor pool() {
        return pool;
    }

    Duration leaseDuration() {
        return props.leaseDuration();
    }
}
