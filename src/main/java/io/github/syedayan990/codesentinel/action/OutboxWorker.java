package io.github.syedayan990.codesentinel.action;

import io.github.syedayan990.codesentinel.action.ApprovalRepository.ApprovalRow;
import io.github.syedayan990.codesentinel.action.OutboxRepository.Claimed;
import io.github.syedayan990.codesentinel.action.OutboxRepository.Exhausted;
import io.github.syedayan990.codesentinel.agent.AgentErrorCode;
import io.github.syedayan990.codesentinel.agent.AgentRunStatus;
import io.github.syedayan990.codesentinel.audit.AuditLog;
import io.github.syedayan990.codesentinel.audit.AuditLog.ActorType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.github.syedayan990.codesentinel.audit.AuditLog.details;

/**
 * Executes APPROVED actions from the transactional outbox.
 *
 * <p>Execution model:
 *
 * <ul>
 *     <li>Claims one row at a time using a database lease.</li>
 *     <li>Re-reads the approval and verifies its status and payload hash.</li>
 *     <li>On retry, searches GitHub for the approval marker before posting.</li>
 *     <li>Records DONE, run COMPLETED and audit atomically.</li>
 *     <li>Retries transient failures with exponential backoff.</li>
 *     <li>Records permanent failures and run FAILED atomically.</li>
 *     <li>Recovers expired leases whose final attempt was exhausted.</li>
 * </ul>
 *
 * <p>No database transaction is held open during a GitHub API call.
 */
@Component
public class OutboxWorker implements SmartLifecycle {

    private static final Logger log =
            LoggerFactory.getLogger(OutboxWorker.class);

    static final Duration MAX_BACKOFF = Duration.ofMinutes(10);

    /**
     * Clock-skew margin for the retry-time GitHub marker search.
     */
    static final Duration MARKER_LOOKBACK = Duration.ofMinutes(5);

    private final OutboxRepository outbox;
    private final ApprovalRepository approvals;
    private final ApprovalService approvalService;
    private final GitHubActionClient github;
    private final AuditLog audit;
    private final ActionProperties props;
    private final TransactionTemplate tx;

    /**
     * Stable process identity for diagnostics only. It is NEVER the database lease token: each claim gets its
     * own fresh token ({@link Claimed#leaseToken()}), and every owner-fenced update uses that claim's token.
     */
    private final String workerId;

    private final AtomicBoolean running = new AtomicBoolean();

    private volatile ScheduledExecutorService scheduler;

    // ------------------------------------------------------------------
    // Constructor
    // ------------------------------------------------------------------

    public OutboxWorker(
            OutboxRepository outbox,
            ApprovalRepository approvals,
            ApprovalService approvalService,
            GitHubActionClient github,
            AuditLog audit,
            ActionProperties props,
            PlatformTransactionManager transactionManager
    ) {

        this.outbox = Objects.requireNonNull(outbox, "outbox");
        this.approvals = Objects.requireNonNull(approvals, "approvals");
        this.approvalService =
                Objects.requireNonNull(approvalService, "approvalService");
        this.github = Objects.requireNonNull(github, "github");
        this.audit = Objects.requireNonNull(audit, "audit");
        this.props = Objects.requireNonNull(props, "props");

        Objects.requireNonNull(
                transactionManager,
                "transactionManager"
        );

        this.tx = new TransactionTemplate(transactionManager);

        this.tx.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW
        );

        this.tx.setTimeout(30);

        this.workerId = defaultWorkerId();
    }

    // ------------------------------------------------------------------
    // Polling
    // ------------------------------------------------------------------

    /**
     * Claims and processes up to outboxBatchSize rows.
     *
     * <p>Rows are claimed individually instead of claiming the entire
     * batch upfront. This prevents later rows from losing their leases
     * while an earlier row is waiting on a GitHub API request.
     *
     * @return number of rows claimed during this poll
     */
    public int pollOnce() {

        // First recover rows whose last attempt expired while the worker
        // was processing them.
        finalizeExpiredExhausted();

        int processed = 0;
        int batchSize = props.outboxBatchSize();

        for (int i = 0; i < batchSize; i++) {

            List<Claimed> claimed = outbox.claimDue(
                    props.outboxLease(),
                    1
            );

            if (claimed.isEmpty()) {
                break;
            }

            Claimed claim = claimed.get(0);

            processed++;

            try {

                process(claim);

            } catch (RuntimeException e) {

                /*
                 * An unexpected failure leaves the row IN_PROGRESS.
                 * Once its lease expires, another worker can reclaim it.
                 *
                 * On a subsequent attempt, the GitHub marker search
                 * protects against duplicate writes.
                 */
                log.warn(
                        "Outbox {} could not be processed: {}",
                        claim.id(),
                        e.getClass().getSimpleName()
                );
            }
        }

        return processed;
    }

    // ------------------------------------------------------------------
    // Process one claimed row
    // ------------------------------------------------------------------

    /**
     * Why an outbox row must NOT be executed, or null when it may.
     * <p>
     * Only an approval APPROVED by a human (decidedBy set) whose payload still matches its approved
     * SHA-256 may reach GitHub. Nothing is ever executed automatically.
     *
     * @return APPROVAL_NOT_APPROVED for a missing approval, any status other than APPROVED, or no deciding
     * user; PAYLOAD_HASH_MISMATCH when the stored payload no longer matches its hash; otherwise null
     */
    public static ActionErrorCode refusal(ApprovalRow approval) {

        if (approval == null
                || approval.status() != ApprovalStatus.APPROVED
                || approval.decidedBy() == null) {

            return ActionErrorCode.APPROVAL_NOT_APPROVED;
        }

        String actualHash = ActionDraft.sha256(
                approval.type(),
                approval.title(),
                approval.prNumber(),
                approval.body()
        );

        if (!actualHash.equals(approval.payloadSha256())) {
            return ActionErrorCode.PAYLOAD_HASH_MISMATCH;
        }

        return null;
    }

    void process(Claimed claim) {

        Objects.requireNonNull(claim, "claim");

        Optional<ApprovalRow> found =
                approvals.findForExecution(claim.approvalId());

        /*
         * An outbox row may only execute a payload a human APPROVED
         * (decided_by set) and that still matches the approved hash.
         * Missing or unapproved -> APPROVAL_NOT_APPROVED; changed
         * payload -> PAYLOAD_HASH_MISMATCH. No GitHub call either way.
         */
        ActionErrorCode refused = refusal(found.orElse(null));

        if (refused != null) {

            fail(
                    claim,
                    found.orElse(null),
                    refused
            );

            return;
        }

        ApprovalRow approval = found.get();

        /*
         * This should not happen with a correctly configured
         * claim query, but retain a defensive check.
         */
        if (claim.attempts() > claim.maxAttempts()) {

            fail(
                    claim,
                    approval,
                    ActionErrorCode.MAX_ATTEMPTS
            );

            return;
        }

        try {

            String marker = ActionDraft.marker(approval.id());

            Optional<GitHubActionClient.Created> existing =
                    Optional.empty();

            /*
             * If this is a retry, the previous attempt may have
             * successfully written to GitHub but crashed before
             * committing the outbox transaction.
             *
             * Search for the marker before attempting another write.
             */
            if (claim.attempts() > 1) {

                var since = claim.createdAt().minus(MARKER_LOOKBACK);

                existing = approval.type() == ActionType.CREATE_ISSUE
                        ? github.findIssueWithMarker(
                        approval.userId(),
                        approval.repoFullName(),
                        marker,
                        since
                )
                        : github.findCommentWithMarker(
                        approval.userId(),
                        approval.repoFullName(),
                        approval.prNumber(),
                        marker,
                        since
                );
            }

            GitHubActionClient.Created created;

            if (existing.isPresent()) {

                // Adopt the item created by the earlier attempt.
                created = existing.get();

            } else {

                // No previous write found: execute the approved action.
                created = executeGitHubAction(approval);
            }

            done(
                    claim,
                    approval,
                    created,
                    existing.isPresent()
            );

        } catch (GitHubActionException e) {

            if (e.retryable()
                    && claim.attempts() < claim.maxAttempts()) {

                retry(claim, e.code());

            } else {

                // Permanent failure or final attempt exhausted.
                fail(claim, approval, e.code());
            }
        }
    }

    // ------------------------------------------------------------------
    // GitHub execution
    // ------------------------------------------------------------------

    private GitHubActionClient.Created executeGitHubAction(
            ApprovalRow approval
    ) {

        return switch (approval.type()) {

            case CREATE_ISSUE -> github.createIssue(
                    approval.userId(),
                    approval.repoFullName(),
                    approval.title(),
                    approval.body()
            );

            case COMMENT_ON_PR -> github.commentOnPullRequest(
                    approval.userId(),
                    approval.repoFullName(),
                    approval.prNumber(),
                    approval.body()
            );
        };
    }

    // ------------------------------------------------------------------
    // DONE
    // ------------------------------------------------------------------

    /**
     * Persists successful execution.
     * <p>
     * Outbox DONE, run COMPLETED and audit must commit together.
     * If the run transition or audit fails, the outbox update rolls back.
     */
    private void done(
            Claimed claim,
            ApprovalRow approval,
            GitHubActionClient.Created created,
            boolean adopted
    ) {

        Objects.requireNonNull(created, "created");

        if (created.id() == null || created.id().isBlank()) {
            throw new IllegalArgumentException(
                    "GitHub returned an invalid external ID"
            );
        }

        if (created.url() == null || created.url().isBlank()) {
            throw new IllegalArgumentException(
                    "GitHub returned an invalid external URL"
            );
        }

        Boolean completed = tx.execute(transaction -> {

            /*
             * This update succeeds only while this worker still
             * owns an unexpired lease.
             */
            if (!outbox.markDone(
                    claim.id(),
                    claim.leaseToken(),
                    created.id(),
                    created.url()
            )) {

                // Lease lost. Another worker owns recovery.
                return false;
            }

            /*
             * Do not silently commit DONE while the run remains
             * EXECUTING.
             */
            boolean transitioned = approvals.transitionRun(
                    approval.runId(),
                    AgentRunStatus.EXECUTING,
                    AgentRunStatus.COMPLETED,
                    null
            );

            if (!transitioned) {

                throw new IllegalStateException(
                        "Could not transition action run to COMPLETED"
                );
            }

            audit.record(
                    ActorType.SYSTEM,
                    approval.userId(),
                    "ACTION_EXECUTED",
                    "APPROVAL",
                    approval.id().toString(),
                    details(
                            "runId", approval.runId(),
                            "actionType", approval.type(),
                            "repo", approval.repoFullName(),
                            "externalId", created.id(),
                            "externalUrl", created.url(),
                            "attempts", claim.attempts(),
                            "adoptedExisting", adopted
                    )
            );

            return true;
        });

        if (Boolean.TRUE.equals(completed)) {

            log.info(
                    "Outbox {} DONE (approval {}, attempt {})",
                    claim.id(),
                    approval.id(),
                    claim.attempts()
            );

        } else {

            log.warn(
                    "Outbox {} completion skipped because its lease was lost",
                    claim.id()
            );
        }
    }

    // ------------------------------------------------------------------
    // RETRY
    // ------------------------------------------------------------------

    /**
     * Schedules a retry with capped exponential backoff.
     * <p>
     * Attempt 1: base delay
     * Attempt 2: 2 x base delay
     * Attempt 3: 4 x base delay
     * ...
     * <p>
     * Maximum delay: 10 minutes.
     */
    private void retry(
            Claimed claim,
            ActionErrorCode code
    ) {

        int exponent = Math.min(
                10,
                Math.max(0, claim.attempts() - 1)
        );

        long factor = 1L << exponent;

        Duration delay = props.outboxRetryBase()
                .multipliedBy(factor);

        if (delay.compareTo(MAX_BACKOFF) > 0) {
            delay = MAX_BACKOFF;
        }

        Duration finalDelay = delay;

        Boolean scheduled = tx.execute(transaction ->
                outbox.markRetry(
                        claim.id(),
                        claim.leaseToken(),
                        code,
                        finalDelay
                )
        );

        if (Boolean.TRUE.equals(scheduled)) {

            log.warn(
                    "Outbox {} attempt {} failed with {}; retry in {} seconds",
                    claim.id(),
                    claim.attempts(),
                    code,
                    finalDelay.toSeconds()
            );

        } else {

            log.warn(
                    "Outbox {} retry was not recorded because its lease was lost",
                    claim.id()
            );
        }
    }

    // ------------------------------------------------------------------
    // FAILED
    // ------------------------------------------------------------------

    /**
     * Marks a failed outbox row and, when its approval is still
     * APPROVED, transitions its action run to FAILED.
     * <p>
     * All database changes and the audit record are atomic.
     */
    private void fail(
            Claimed claim,
            ApprovalRow approval,
            ActionErrorCode code
    ) {

        Boolean failed = tx.execute(transaction -> {

            if (!outbox.markFailed(
                    claim.id(),
                    claim.leaseToken(),
                    code
            )) {

                // Do not overwrite another worker's result.
                return false;
            }

            /*
             * An APPROVED action should have an EXECUTING run.
             * A non-approved or missing approval must not cause
             * an unrelated terminal run to be transitioned.
             */
            if (approval != null
                    && approval.status() == ApprovalStatus.APPROVED) {

                boolean transitioned = approvals.transitionRun(
                        approval.runId(),
                        AgentRunStatus.EXECUTING,
                        AgentRunStatus.FAILED,
                        AgentErrorCode.ACTION_FAILED
                );

                if (!transitioned) {

                    throw new IllegalStateException(
                            "Could not transition action run to FAILED"
                    );
                }
            }

            if (approval != null) {

                audit.record(
                        ActorType.SYSTEM,
                        approval.userId(),
                        "ACTION_FAILED",
                        "APPROVAL",
                        approval.id().toString(),
                        details(
                                "runId", approval.runId(),
                                "actionType", approval.type(),
                                "repo", approval.repoFullName(),
                                "errorCode", code,
                                "attempts", claim.attempts()
                        )
                );

            } else {

                /*
                 * Missing approval is an unexpected integrity case.
                 * Still record the outbox failure without inventing
                 * approval or repository details.
                 */
                audit.record(
                        ActorType.SYSTEM,
                        null,
                        "ACTION_FAILED",
                        "APPROVAL",
                        claim.approvalId().toString(),
                        details(
                                "errorCode", code,
                                "attempts", claim.attempts()
                        )
                );
            }

            return true;
        });

        if (Boolean.TRUE.equals(failed)) {

            log.warn(
                    "Outbox {} FAILED with {}",
                    claim.id(),
                    code
            );

        } else {

            log.warn(
                    "Outbox {} failure was not recorded because its lease was lost",
                    claim.id()
            );
        }
    }

    // ------------------------------------------------------------------
    // Exhausted lease recovery
    // ------------------------------------------------------------------

    /**
     * Recovers rows whose final attempt crashed or whose worker stopped
     * before recording a result.
     * <p>
     * The repository method atomically changes expired, exhausted
     * IN_PROGRESS rows to FAILED and returns their IDs.
     * <p>
     * The associated agent-run transition and audit records are included
     * in this same transaction.
     */
    private int finalizeExpiredExhausted() {

        Integer count = tx.execute(transaction -> {

            List<Exhausted> exhausted =
                    outbox.failExpiredExhausted(props.outboxBatchSize());

            for (Exhausted entry : exhausted) {

                Optional<ApprovalRow> found =
                        approvals.findForExecution(entry.approvalId());

                if (found.isPresent()) {

                    ApprovalRow approval = found.get();

                    if (approval.status() != ApprovalStatus.APPROVED) {

                        throw new IllegalStateException(
                                "Exhausted outbox row has a non-approved approval"
                        );
                    }

                    boolean transitioned = approvals.transitionRun(
                            approval.runId(),
                            AgentRunStatus.EXECUTING,
                            AgentRunStatus.FAILED,
                            AgentErrorCode.ACTION_FAILED
                    );

                    if (!transitioned) {

                        throw new IllegalStateException(
                                "Could not transition exhausted action run to FAILED"
                        );
                    }

                    audit.record(
                            ActorType.SYSTEM,
                            approval.userId(),
                            "ACTION_FAILED",
                            "APPROVAL",
                            approval.id().toString(),
                            details(
                                    "runId", approval.runId(),
                                    "actionType", approval.type(),
                                    "repo", approval.repoFullName(),
                                    "errorCode", ActionErrorCode.MAX_ATTEMPTS,
                                    "reason", "FINAL_ATTEMPT_LEASE_EXPIRED"
                            )
                    );

                } else {

                    audit.record(
                            ActorType.SYSTEM,
                            null,
                            "ACTION_FAILED",
                            "APPROVAL",
                            entry.approvalId().toString(),
                            details(
                                    "errorCode", ActionErrorCode.MAX_ATTEMPTS,
                                    "reason", "FINAL_ATTEMPT_LEASE_EXPIRED"
                            )
                    );
                }
            }

            return exhausted.size();
        });

        return count == null ? 0 : count;
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    @Override
    public void start() {

        if (!running.compareAndSet(false, true)) {
            return;
        }

        ScheduledExecutorService executor =
                Executors.newSingleThreadScheduledExecutor(r -> {

                    Thread thread = new Thread(
                            r,
                            "action-outbox"
                    );

                    thread.setDaemon(true);

                    return thread;
                });

        long pollInterval =
                props.outboxPollInterval().toMillis();

        long sweepInterval =
                props.expirySweepInterval().toMillis();

        try {

            executor.scheduleWithFixedDelay(
                    this::safePoll,
                    pollInterval,
                    pollInterval,
                    TimeUnit.MILLISECONDS
            );

            executor.scheduleWithFixedDelay(
                    this::safeSweep,
                    sweepInterval,
                    sweepInterval,
                    TimeUnit.MILLISECONDS
            );

            scheduler = executor;

        } catch (RuntimeException e) {

            running.set(false);
            executor.shutdownNow();

            throw e;
        }
    }

    private void safePoll() {

        try {

            pollOnce();

        } catch (RuntimeException e) {

            log.warn(
                    "Outbox poll failed: {}",
                    e.getClass().getSimpleName()
            );
        }
    }

    private void safeSweep() {

        try {

            int expired = approvalService.expireDue();

            if (expired > 0) {

                log.info(
                        "Expired {} pending approval(s)",
                        expired
                );
            }

        } catch (RuntimeException e) {

            log.warn(
                    "Approval expiry sweep failed: {}",
                    e.getClass().getSimpleName()
            );
        }
    }

    @Override
    public void stop() {

        if (!running.compareAndSet(true, false)) {
            return;
        }

        ScheduledExecutorService executor = scheduler;

        if (executor == null) {
            return;
        }

        executor.shutdown();

        try {

            if (!executor.awaitTermination(
                    20,
                    TimeUnit.SECONDS
            )) {

                /*
                 * Any unfinished row remains protected by its lease.
                 * Another worker can recover it after lease expiry.
                 */
                executor.shutdownNow();
            }

        } catch (InterruptedException e) {

            executor.shutdownNow();

            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    /**
     * Stop this worker before ordinary beans and the DataSource.
     */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 100;
    }

    // ------------------------------------------------------------------
    // Test support
    // ------------------------------------------------------------------

    String workerId() {
        return workerId;
    }

    // ------------------------------------------------------------------
    // Worker identity
    // ------------------------------------------------------------------

    static String defaultWorkerId() {

        String host;

        try {

            host = InetAddress.getLocalHost().getHostName();

        } catch (Exception e) {

            host = "host";
        }

        String safeHost = host.replaceAll(
                "[^A-Za-z0-9.-]",
                ""
        );

        long processId =
                ManagementFactory.getRuntimeMXBean().getPid();

        String id = "outbox:"
                + safeHost
                + ":"
                + processId
                + ":"
                + UUID.randomUUID()
                .toString()
                .substring(0, 8);

        return id.length() > 100
                ? id.substring(id.length() - 100)
                : id;
    }
}