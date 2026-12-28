package in.CodeSentinel.CodeSentinel_AI.action;

import in.CodeSentinel.CodeSentinel_AI.action.ApprovalRepository.ApprovalRow;
import in.CodeSentinel.CodeSentinel_AI.agent.AgentErrorCode;
import in.CodeSentinel.CodeSentinel_AI.agent.AgentRunStatus;
import in.CodeSentinel.CodeSentinel_AI.audit.AuditLog;
import in.CodeSentinel.CodeSentinel_AI.audit.AuditLog.ActorType;
import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.guard.OutputGuard;
import in.CodeSentinel.CodeSentinel_AI.guard.OutputGuard.RiskFlag;
import in.CodeSentinel.CodeSentinel_AI.guard.RiskPolicy;
import in.CodeSentinel.CodeSentinel_AI.guard.TaintLabel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static in.CodeSentinel.CodeSentinel_AI.audit.AuditLog.details;

/**
 * Human approval of agent write actions.
 *
 * <p>Responsibilities:
 *
 * <ul>
 *   <li>Open a PENDING approval and move the owning ACTION run to
 *       WAITING_APPROVAL atomically.</li>
 *   <li>Allow the approval owner to APPROVE or REJECT.</li>
 *   <li>Check GitHub write scope before approving, outside any database
 *       transaction.</li>
 *   <li>Create an outbox row only after a successful approval.</li>
 *   <li>Maintain idempotent decisions and transactional audit records.</li>
 *   <li>Expire pending approvals and cancel their waiting runs.</li>
 * </ul>
 *
 * <p>Lock order for decisions:
 * agent_runs -> approvals -> outbox.
 *
 * <p>No database transaction is held open during a GitHub API call.
 * Logs contain IDs and statuses only, never titles, bodies or tokens.
 */
@Service
public class ApprovalService {

    private static final Logger log =
            LoggerFactory.getLogger(ApprovalService.class);

    static final int EXPIRY_BATCH = 50;

    private static final int MAX_WORKER_ID_LENGTH = 100;
    private static final int MAX_REPOSITORY_NAME_LENGTH = 500;

    // ------------------------------------------------------------------
    // API response records
    // ------------------------------------------------------------------

    public record ExecutionView(
            String status,
            int attempts,
            String externalUrl,
            String lastErrorCode,
            Instant completedAt
    ) {
    }

    /**
     * The exact proposal shown to the human for review.
     * The body is intentionally included because it is the payload
     * that will be posted after approval.
     */
    public record ApprovalView(
            UUID id,
            UUID runId,
            long repoId,
            String repoFullName,
            ActionType actionType,
            ApprovalStatus status,
            String title,
            Integer prNumber,
            String body,
            String payloadSha256,
            Instant createdAt,
            Instant expiresAt,
            Instant decidedAt,
            ExecutionView execution,
            /* Part 9: the proposal is based on untrusted content (always true for agent proposals). */
            boolean tainted,
            /* Part 9: sorted label names (V8 approvals.taint_labels). */
            List<String> taintLabels,
            /* Part 9: sorted risk flag names found in the proposed text (V8 approvals.risk_flags). */
            List<String> riskFlags,
            /* Part 9: APPROVE needs "acknowledgeRisks": true in addition to the normal human approval. */
            boolean requiresRiskAcknowledgement
    ) {
    }

    public record DecisionResult(
            ApprovalView approval,
            boolean alreadyDecided
    ) {
    }

    private enum TxResult {
        APPLIED,
        ALREADY_DONE,
        CONFLICT,
        EXPIRED,
        RUN_NOT_WAITING,
        /** Part 9: re-checked on the locked row; nothing was changed. */
        RISK_ACKNOWLEDGEMENT_REQUIRED
    }

    // ------------------------------------------------------------------
    // Dependencies
    // ------------------------------------------------------------------

    private final ApprovalRepository approvals;
    private final OutboxRepository outbox;
    private final AuditLog audit;
    private final GitHubActionClient github;

    /** Phase O2: GitHub App mode switch; null in unit tests (OAuth). */
    private in.CodeSentinel.CodeSentinel_AI.github.RepoAccessTokens repoTokens;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void repoTokens(in.CodeSentinel.CodeSentinel_AI.github.RepoAccessTokens tokens) {
        this.repoTokens = tokens;
    }
    private final ActionProperties props;
    private final TransactionTemplate tx;

    public ApprovalService(
            ApprovalRepository approvals,
            OutboxRepository outbox,
            AuditLog audit,
            GitHubActionClient github,
            ActionProperties props,
            PlatformTransactionManager transactionManager
    ) {

        this.approvals = Objects.requireNonNull(approvals);
        this.outbox = Objects.requireNonNull(outbox);
        this.audit = Objects.requireNonNull(audit);
        this.github = Objects.requireNonNull(github);
        this.props = Objects.requireNonNull(props);

        Objects.requireNonNull(transactionManager);

        this.tx = new TransactionTemplate(transactionManager);

        this.tx.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW
        );

        this.tx.setTimeout(30);
    }

    // ------------------------------------------------------------------
    // Worker side: open approval
    // ------------------------------------------------------------------

    /**
     * Atomically performs:
     * <p>
     * RUNNING -> WAITING_APPROVAL
     * INSERT approvals (PENDING)
     * INSERT audit_log (APPROVAL_REQUESTED)
     * <p>
     * All three operations commit or roll back together.
     * <p>
     * Part 9: the approval stores the taint of everything the draft was based on and the risk flags found in
     * the exact proposed text ({@link OutputGuard#riskFlags}). Both are immutable once stored (V8).
     *
     * @param taint must contain {@link TaintLabel#UNTRUSTED_REPO_CONTENT}: an agent proposal is always based
     *              on repository content
     * @return false if the worker no longer owns a valid run lease.
     */
    public boolean openForRun(
            UUID runId,
            long userId,
            long repoId,
            String repoFullName,
            String workerId,
            Integer totalTokens,
            ActionDraft draft,
            Set<TaintLabel> taint
    ) {

        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(draft, "draft");
        Objects.requireNonNull(taint, "taint");

        requirePositive(userId, "userId");
        requirePositive(repoId, "repoId");
        requireWorkerId(workerId);
        requireRepositoryName(repoFullName);

        if (totalTokens != null && totalTokens < 0) {
            throw new IllegalArgumentException(
                    "totalTokens must not be negative"
            );
        }

        if (!taint.contains(TaintLabel.UNTRUSTED_REPO_CONTENT)) {
            throw new IllegalArgumentException(
                    "an agent proposal must carry UNTRUSTED_REPO_CONTENT"
            );
        }

        Set<RiskFlag> flags = OutputGuard.riskFlags(
                draft.title(),
                draft.body(),
                repoFullName
        );

        boolean acknowledgementRequired =
                RiskPolicy.requiresAcknowledgement(taint, flags);

        Boolean opened = tx.execute(transaction -> {

            // First verify that this worker still owns the ACTION run.
            if (!approvals.openRun(
                    runId,
                    workerId,
                    totalTokens
            )) {
                return false;
            }

            // Then insert the immutable PENDING proposal.
            approvals.insertPending(
                    runId,
                    userId,
                    repoId,
                    draft,
                    props.approvalTtl(),
                    taint,
                    flags
            );

            // Audit entry joins this same transaction.
            audit.record(
                    ActorType.AGENT,
                    userId,
                    "APPROVAL_REQUESTED",
                    "APPROVAL",
                    draft.approvalId().toString(),
                    details(
                            "runId", runId,
                            "actionType", draft.type(),
                            "repo", repoFullName,
                            "prNumber", draft.prNumber(),
                            "title", draft.title(),
                            "bodyChars", draft.body().length(),
                            "payloadSha256", draft.sha256(),
                            "taintLabels", ApprovalRepository.csv(taint),
                            "riskFlags", ApprovalRepository.csv(flags),
                            "riskAcknowledgementRequired", acknowledgementRequired
                    )
            );

            return true;
        });

        return Boolean.TRUE.equals(opened);
    }

    // ------------------------------------------------------------------
    // Human decision
    // ------------------------------------------------------------------

    /**
     * Processes an APPROVE or REJECT decision.
     * <p>
     * Repeating the same decision is idempotent.
     * Attempting the opposite decision returns HTTP 409.
     * <p>
     * Without {@code acknowledgeRisks}: a risky proposal cannot be approved (Part 9).
     */
    public DecisionResult decide(
            long userId,
            UUID approvalId,
            ApprovalDecision decision
    ) {
        return decide(userId, approvalId, decision, false);
    }

    /**
     * Processes an APPROVE or REJECT decision.
     * <p>
     * Part 9: APPROVE of a proposal whose {@link ApprovalRow#requiresRiskAcknowledgement()} is true also
     * needs {@code acknowledgeRisks = true}. Without it: 409 {@link RiskAcknowledgementRequiredException},
     * a separate RISK_ACKNOWLEDGEMENT_REQUIRED audit entry, and nothing else: no approval, no outbox row,
     * no GitHub call. The check runs only after the user-scoped lookup (another user's approval is 404) and
     * after the idempotency / expiry rules. REJECT never needs it.
     *
     * @param acknowledgeRisks the human read the flagged proposal and accepts its risks
     */
    public DecisionResult decide(
            long userId,
            UUID approvalId,
            ApprovalDecision decision,
            boolean acknowledgeRisks
    ) {

        requirePositive(userId, "userId");
        Objects.requireNonNull(approvalId, "approvalId");

        if (decision == null) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_DECISION",
                    "decision must be APPROVE or REJECT."
            );
        }

        // Initial user-scoped lookup. This does not lock the row.
        ApprovalRow current = approvals.find(
                approvalId,
                userId
        ).orElseThrow(ApprovalService::notFound);

        switch (ApprovalRules.evaluate(
                current.status(),
                decision,
                current.expired()
        )) {

            case ALREADY_DONE -> {
                return new DecisionResult(
                        view(current),
                        true
                );
            }

            case CONFLICT -> throw alreadyDecided(current.status());

            case EXPIRED -> {
                expireDue();
                throw expired();
            }

            case APPLY -> {
                // Continue with the decision.
            }
        }

        /*
         * Part 9: the second key for risky proposals. Ownership was verified by the
         * user-scoped lookup above, so no other user's metadata can be revealed here.
         * Nothing changes: no approval, no outbox row, no GitHub call.
         */
        if (decision == ApprovalDecision.APPROVE
                && current.requiresRiskAcknowledgement()
                && !acknowledgeRisks) {

            refuseWithoutAcknowledgement(userId, current);
        }

        /*
         * A GitHub API call is deliberately performed before starting
         * the database transaction.
         *
         * No database lock should be held during this network request.
         */
        if (decision == ApprovalDecision.APPROVE) {
            requireWriteScope(userId, current);
        }

        // Apply the actual decision under row locks.
        TxResult result = tx.execute(
                transaction -> apply(
                        userId,
                        approvalId,
                        decision,
                        acknowledgeRisks
                )
        );

        TxResult resolved = result == null
                ? TxResult.CONFLICT
                : result;

        ApprovalRow after = approvals.find(
                approvalId,
                userId
        ).orElseThrow(ApprovalService::notFound);

        switch (resolved) {

            case APPLIED -> {

                log.info(
                        "Approval {} {} by user {}",
                        approvalId,
                        after.status(),
                        userId
                );

                return new DecisionResult(
                        view(after),
                        false
                );
            }

            case ALREADY_DONE -> {
                return new DecisionResult(
                        view(after),
                        true
                );
            }

            case EXPIRED -> {
                expireDue();
                throw expired();
            }

            case RUN_NOT_WAITING -> throw new ApiException(
                    HttpStatus.CONFLICT,
                    "RUN_NOT_WAITING_FOR_APPROVAL",
                    "The agent run is not waiting for approval."
            );

            case RISK_ACKNOWLEDGEMENT_REQUIRED -> refuseWithoutAcknowledgement(userId, after);

            case CONFLICT -> throw stateChanged();
        }

        throw stateChanged();
    }

    /**
     * Part 9: records RISK_ACKNOWLEDGEMENT_REQUIRED in its own short transaction (no approval state is
     * changed) and throws the 409.
     */
    private void refuseWithoutAcknowledgement(long userId, ApprovalRow approval) {

        tx.executeWithoutResult(transaction ->
                audit.record(
                        ActorType.USER,
                        userId,
                        "RISK_ACKNOWLEDGEMENT_REQUIRED",
                        "APPROVAL",
                        approval.id().toString(),
                        details(
                                "runId", approval.runId(),
                                "actionType", approval.type(),
                                "repo", approval.repoFullName(),
                                "taintLabels", ApprovalRepository.csv(approval.taintLabels()),
                                "riskFlags", ApprovalRepository.csv(approval.riskFlags())
                        )
                )
        );

        throw new RiskAcknowledgementRequiredException(
                approval.taintLabels(),
                approval.riskFlags()
        );
    }

    // ------------------------------------------------------------------
    // Transactional decision application
    // ------------------------------------------------------------------

    /**
     * Executes the decision transaction.
     * <p>
     * Lock order:
     * 1. agent_runs
     * 2. approvals
     * 3. outbox
     * <p>
     * The user-scoped lookup before locking is only used to discover
     * the run ID. The locked rows are revalidated afterwards.
     */
    private TxResult apply(
            long userId,
            UUID approvalId,
            ApprovalDecision decision,
            boolean acknowledgeRisks
    ) {

        Optional<ApprovalRow> before =
                approvals.find(approvalId, userId);

        if (before.isEmpty()) {
            return TxResult.CONFLICT;
        }

        // Lock the run first.
        Optional<AgentRunStatus> runStatus =
                approvals.lockRunStatus(
                        before.get().runId(),
                        userId
                );

        // Then lock the approval.
        ApprovalRow approval = approvals.lockForDecision(
                approvalId,
                userId
        ).orElse(null);

        if (approval == null || runStatus.isEmpty()) {
            return TxResult.CONFLICT;
        }

        /*
         * Re-evaluate using the locked approval state.
         * This handles concurrent approvals, rejections and expirations.
         */
        switch (ApprovalRules.evaluate(
                approval.status(),
                decision,
                approval.expired()
        )) {

            case ALREADY_DONE -> {
                return TxResult.ALREADY_DONE;
            }

            case CONFLICT -> {
                return TxResult.CONFLICT;
            }

            case EXPIRED -> {
                return TxResult.EXPIRED;
            }

            case APPLY -> {
                // Continue.
            }
        }

        if (runStatus.get() != AgentRunStatus.WAITING_APPROVAL) {
            return TxResult.RUN_NOT_WAITING;
        }

        boolean approve = decision == ApprovalDecision.APPROVE;

        // Part 9: re-checked on the LOCKED row, before anything is written.
        boolean acknowledgementRequired = approval.requiresRiskAcknowledgement();

        if (approve && acknowledgementRequired && !acknowledgeRisks) {
            return TxResult.RISK_ACKNOWLEDGEMENT_REQUIRED;
        }

        ApprovalStatus targetStatus = approve
                ? ApprovalStatus.APPROVED
                : ApprovalStatus.REJECTED;

        // Apply the human's decision.
        if (!approvals.decide(
                approvalId,
                userId,
                targetStatus
        )) {
            return TxResult.CONFLICT;
        }

        // ----------------------------------------------------------
        // APPROVE
        // ----------------------------------------------------------

        if (approve) {

            /*
             * This must insert exactly one outbox row.
             *
             * If insertion fails, throw so that the approval decision
             * is rolled back too.
             */
            int inserted = outbox.insertForApproval(
                    approvalId,
                    props.outboxMaxAttempts()
            );

            if (inserted != 1) {
                throw new IllegalStateException(
                        "Expected exactly one outbox row for approval "
                                + approvalId
                                + " but inserted "
                                + inserted
                );
            }

            /*
             * Move WAITING_APPROVAL -> EXECUTING.
             * Failure must roll back the approval and outbox insert.
             */
            boolean transitioned = approvals.transitionRun(
                    approval.runId(),
                    AgentRunStatus.WAITING_APPROVAL,
                    AgentRunStatus.EXECUTING,
                    null
            );

            if (!transitioned) {
                throw new IllegalStateException(
                        "Could not transition action run to EXECUTING"
                );
            }

        } else {

            // ------------------------------------------------------
            // REJECT
            // ------------------------------------------------------

            boolean transitioned = approvals.transitionRun(
                    approval.runId(),
                    AgentRunStatus.WAITING_APPROVAL,
                    AgentRunStatus.CANCELLED,
                    AgentErrorCode.REJECTED_BY_USER
            );

            if (!transitioned) {
                throw new IllegalStateException(
                        "Could not cancel rejected action run"
                );
            }
        }

        // ----------------------------------------------------------
        // Audit
        // ----------------------------------------------------------

        audit.record(
                ActorType.USER,
                userId,
                approve ? "APPROVED" : "REJECTED",
                "APPROVAL",
                approvalId.toString(),
                details(
                        "runId", approval.runId(),
                        "actionType", approval.type(),
                        "repo", approval.repoFullName(),
                        "prNumber", approval.prNumber(),
                        "title", approval.title(),
                        "payloadSha256", approval.payloadSha256(),
                        "taintLabels", ApprovalRepository.csv(approval.taintLabels()),
                        "riskFlags", ApprovalRepository.csv(approval.riskFlags()),
                        "riskAcknowledgementRequired", acknowledgementRequired,
                        "riskAcknowledged", approve && acknowledgementRequired && acknowledgeRisks
                )
        );

        return TxResult.APPLIED;
    }

    // ------------------------------------------------------------------
    // GitHub write scope verification
    // ------------------------------------------------------------------

    /**
     * Checks whether the user's currently stored GitHub token has the
     * scope needed for the repository.
     * <p>
     * This method must remain outside the approval transaction because
     * it makes a network request to GitHub.
     */
    private void requireWriteScope(
            long userId,
            ApprovalRow approval
    ) {

        // Phase O2: in GitHub App mode there is no OAuth write scope to check. The write permission is the App
        // installation's "issues: write" for that repository: posting mints a single-use token narrowed to it, and
        // GitHub refuses that token when the permission was not granted (GITHUB_ACCESS_DENIED, nothing is posted).
        if (repoTokens != null && repoTokens.appMode()) {
            return;
        }

        String required = GitHubActionClient.requiredScope(
                approval.repoPrivate()
        );

        Set<String> granted;

        try {

            granted = github.grantedScopes(userId);

        } catch (GitHubActionException e) {

            if (e.code() != ActionErrorCode.GITHUB_REAUTH_REQUIRED) {

                throw new ApiException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "GITHUB_UNAVAILABLE",
                        "Could not check GitHub permissions. Please try again."
                );
            }

            // No usable stored token: request a fresh authorization.
            granted = Set.of();
        }

        if (!GitHubActionClient.canWrite(
                granted,
                approval.repoPrivate()
        )) {

            /*
             * Record the scope-upgrade request in its own short
             * transaction. No approval state is changed.
             */
            tx.executeWithoutResult(transaction ->
                    audit.record(
                            ActorType.USER,
                            userId,
                            "SCOPE_UPGRADE_REQUIRED",
                            "APPROVAL",
                            approval.id().toString(),
                            details(
                                    "requiredScope", required,
                                    "actionType", approval.type(),
                                    "repo", approval.repoFullName()
                            )
                    )
            );

            throw new ScopeUpgradeRequiredException(
                    required,
                    props.scopeUpgradeUrl(required)
            );
        }
    }

    // ------------------------------------------------------------------
    // Expiry sweep
    // ------------------------------------------------------------------

    /**
     * Expires due PENDING approvals and cancels their WAITING_APPROVAL
     * runs in one transaction.
     * <p>
     * Returns the number of approvals expired by this invocation.
     */
    public int expireDue() {

        Integer expiredCount = tx.execute(transaction -> {

            List<ApprovalRepository.Expired> expired =
                    approvals.expireDue(EXPIRY_BATCH);

            for (ApprovalRepository.Expired entry : expired) {

                audit.record(
                        ActorType.SYSTEM,
                        null,
                        "APPROVAL_EXPIRED",
                        "APPROVAL",
                        entry.id().toString(),
                        details(
                                "runId", entry.runId(),
                                "userId", entry.userId()
                        )
                );
            }

            return expired.size();
        });

        return expiredCount == null
                ? 0
                : expiredCount;
    }

    // ------------------------------------------------------------------
    // Reads
    // ------------------------------------------------------------------

    /**
     * Retrieves one approval belonging to the specified user.
     */
    public ApprovalView get(
            long userId,
            UUID approvalId
    ) {

        requirePositive(userId, "userId");
        Objects.requireNonNull(approvalId, "approvalId");

        ApprovalRow approval = approvals.find(
                approvalId,
                userId
        ).orElseThrow(ApprovalService::notFound);

        return view(approval);
    }

    /**
     * Lists the user's approvals.
     */
    public List<ApprovalView> list(
            long userId,
            ApprovalStatus status,
            UUID runId
    ) {

        requirePositive(userId, "userId");

        return approvals.list(
                        userId,
                        status,
                        runId,
                        50
                )
                .stream()
                .map(this::view)
                .toList();
    }

    /**
     * Builds the client-facing approval response and attaches the
     * latest outbox execution state, if an outbox row exists.
     */
    private ApprovalView view(ApprovalRow approval) {

        ExecutionView execution = outbox.findByApproval(approval.id())
                .map(row -> new ExecutionView(
                        row.status(),
                        row.attempts(),
                        row.externalUrl(),
                        row.lastErrorCode(),
                        row.completedAt()
                ))
                .orElse(null);

        return new ApprovalView(
                approval.id(),
                approval.runId(),
                approval.repoId(),
                approval.repoFullName(),
                approval.type(),
                approval.status(),
                approval.title(),
                approval.prNumber(),
                approval.body(),
                approval.payloadSha256(),
                approval.createdAt(),
                approval.expiresAt(),
                approval.decidedAt(),
                execution,
                !approval.taintLabels().isEmpty(),
                sortedNames(approval.taintLabels()),
                sortedNames(approval.riskFlags()),
                approval.requiresRiskAcknowledgement()
        );
    }

    private static List<String> sortedNames(Set<? extends Enum<?>> values) {
        return values.stream().map(Enum::name).sorted().toList();
    }

    // ------------------------------------------------------------------
    // API errors
    // ------------------------------------------------------------------

    static ApiException notFound() {

        return new ApiException(
                HttpStatus.NOT_FOUND,
                "APPROVAL_NOT_FOUND",
                "Approval not found."
        );
    }

    private static ApiException alreadyDecided(ApprovalStatus status) {

        return new ApiException(
                HttpStatus.CONFLICT,
                "APPROVAL_ALREADY_DECIDED",
                "This approval is already " + status.name() + "."
        );
    }

    private static ApiException expired() {

        return new ApiException(
                HttpStatus.CONFLICT,
                "APPROVAL_EXPIRED",
                "This approval has expired."
        );
    }

    private static ApiException stateChanged() {

        return new ApiException(
                HttpStatus.CONFLICT,
                "APPROVAL_STATE_CHANGED",
                "The approval changed while the decision was being processed. "
                        + "Refresh its state before retrying."
        );
    }

    // ------------------------------------------------------------------
    // Validation helpers
    // ------------------------------------------------------------------

    private static void requirePositive(long value, String field) {

        if (value <= 0) {
            throw new IllegalArgumentException(
                    field + " must be positive"
            );
        }
    }

    private static void requireWorkerId(String workerId) {

        if (workerId == null
                || workerId.isBlank()
                || workerId.length() > MAX_WORKER_ID_LENGTH
                || workerId.indexOf('\u0000') >= 0) {

            throw new IllegalArgumentException(
                    "workerId must contain 1..100 valid characters"
            );
        }
    }

    private static void requireRepositoryName(String fullName) {

        if (fullName == null
                || fullName.isBlank()
                || fullName.length() > MAX_REPOSITORY_NAME_LENGTH
                || fullName.indexOf('\u0000') >= 0) {

            throw new IllegalArgumentException(
                    "Invalid repository name"
            );
        }
    }
}