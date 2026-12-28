package in.CodeSentinel.CodeSentinel_AI.action;

import in.CodeSentinel.CodeSentinel_AI.agent.AgentErrorCode;
import in.CodeSentinel.CodeSentinel_AI.agent.AgentRunRepository;
import in.CodeSentinel.CodeSentinel_AI.agent.AgentRunService;
import in.CodeSentinel.CodeSentinel_AI.agent.AgentRunStatus;
import in.CodeSentinel.CodeSentinel_AI.agent.AgentWorker;
import in.CodeSentinel.CodeSentinel_AI.agent.review.ReviewReport;
import in.CodeSentinel.CodeSentinel_AI.budget.DailyTokenLedger;
import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import org.springframework.beans.factory.annotation.Autowired;
import in.CodeSentinel.CodeSentinel_AI.guard.GuardClassifier;
import in.CodeSentinel.CodeSentinel_AI.guard.InputGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

/**
 * Starts an ACTION run based on one of the user's completed REVIEW runs.
 *
 * <p>Endpoint:
 * POST /api/agent/runs/{sourceRunId}/actions
 *
 * <p>The source must:
 *
 * <ul>
 *     <li>Belong to the authenticated user.</li>
 *     <li>Be a REVIEW run, not another ACTION run.</li>
 *     <li>Have an eligible terminal review status.</li>
 *     <li>Contain at least one validated finding.</li>
 * </ul>
 *
 * <p>The new ACTION run inherits the source repository and PR number,
 * uses app.actions.max-steps, and is submitted to the existing
 * AgentWorker queue.
 *
 * <p>This service never calls GitHub and never creates an approval
 * directly. The AgentWorker and AgentActionDrafter handle that flow.
 */
@Service
public class ActionRunService {

    private static final Logger log =
            LoggerFactory.getLogger(ActionRunService.class);

    /**
     * Only a COMPLETED review can be an action source. V7's fk_agent_runs_source_owner requires (and keeps) the
     * source COMPLETED, so any other status would fail at the database; it is refused here first with a clear
     * 409 SOURCE_REVIEW_NOT_COMPLETED.
     */
    static final Set<AgentRunStatus> SOURCE_STATUSES = Set.of(
            AgentRunStatus.COMPLETED
    );

    private static final String INVALID_GOAL = "INVALID_GOAL";
    private static final String INVALID_SOURCE_RUN_ID = "INVALID_SOURCE_RUN_ID";
    private static final String AGENT_RUN_NOT_FOUND = "AGENT_RUN_NOT_FOUND";
    private static final String SOURCE_NOT_A_REVIEW = "SOURCE_NOT_A_REVIEW";
    private static final String SOURCE_HAS_NO_FINDINGS = "SOURCE_HAS_NO_FINDINGS";
    static final String SOURCE_REVIEW_NOT_COMPLETED = "SOURCE_REVIEW_NOT_COMPLETED";
    private static final String AGENT_BUSY = "AGENT_BUSY";

    private final AgentRunRepository runs;
    private final AgentWorker worker;
    private final ActionProperties props;
    private final JsonMapper json;

    /** Part 10: early refusal when the owner's daily budget is already used up (each model call still reserves). */
    private final DailyTokenLedger ledger;

    /** Phase O1: the optional input-guard classifier (off by default); null in unit tests. */
    private GuardClassifier guardClassifier;

    @Autowired(required = false)
    void guardClassifier(GuardClassifier classifier) {
        this.guardClassifier = classifier;
    }

    // ------------------------------------------------------------------
    // Constructor
    // ------------------------------------------------------------------

    /** Without daily accounting (unit tests that do not exercise it). */
    public ActionRunService(
            AgentRunRepository runs,
            AgentWorker worker,
            ActionProperties props,
            JsonMapper json
    ) {
        this(runs, worker, props, json, DailyTokenLedger.DISABLED);
    }

    @Autowired
    public ActionRunService(
            AgentRunRepository runs,
            AgentWorker worker,
            ActionProperties props,
            JsonMapper json,
            DailyTokenLedger ledger
    ) {

        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.runs = Objects.requireNonNull(runs, "runs");
        this.worker = Objects.requireNonNull(worker, "worker");
        this.props = Objects.requireNonNull(props, "props");
        this.json = Objects.requireNonNull(json, "json");
    }

    // ------------------------------------------------------------------
    // Start ACTION run
    // ------------------------------------------------------------------

    /**
     * Creates and queues a new ACTION run.
     *
     * @param userId      authenticated user ID
     * @param sourceRunId user's source REVIEW run
     * @param goal        the user's action request
     * @return newly created ACTION run
     */
    public AgentRunRepository.RunRow start(
            long userId,
            UUID sourceRunId,
            String goal
    ) {

        // --------------------------------------------------------------
        // Validate authenticated user
        // --------------------------------------------------------------

        if (userId < 1) {

            throw new ApiException(
                    HttpStatus.UNAUTHORIZED,
                    "INVALID_USER",
                    "An authenticated user is required."
            );
        }

        // --------------------------------------------------------------
        // Validate source run ID
        // --------------------------------------------------------------

        if (sourceRunId == null) {

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    INVALID_SOURCE_RUN_ID,
                    "A source review run ID is required."
            );
        }

        // --------------------------------------------------------------
        // Validate goal
        // --------------------------------------------------------------

        String cleanGoal = goal == null
                ? ""
                : goal.strip();

        if (cleanGoal.isEmpty()
                || cleanGoal.length() > AgentRunService.MAX_GOAL
                || cleanGoal.indexOf('\u0000') >= 0) {

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    INVALID_GOAL,
                    "The goal must contain between 1 and "
                            + AgentRunService.MAX_GOAL
                            + " valid characters."
            );
        }

        // Part 9: a write run's goal may not override instructions, coerce tools or harvest secrets.
        InputGuard.checkGoal(cleanGoal, true);
        if (guardClassifier != null) {
            guardClassifier.check(cleanGoal, userId, "goal");          // Phase O1: off by default
        }

        // Part 10: refuse early (429) when nothing is left today; every drafting call still reserves
        ledger.requireAvailable(userId);

        // --------------------------------------------------------------
        // Load source run using authenticated user scope
        // --------------------------------------------------------------

        AgentRunRepository.RunRow source = runs.findRun(
                        sourceRunId,
                        userId
                )
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND,
                        AGENT_RUN_NOT_FOUND,
                        "Agent run not found."
                ));

        // --------------------------------------------------------------
        // Verify that the source is a REVIEW run
        // --------------------------------------------------------------

        /*
         * V7 ACTION runs have a non-null source_run_id.
         * REVIEW runs have no source run.
         *
         * findRun() above already established that this ID exists
         * and belongs to the authenticated user.
         */
        if (runs.findSourceRunId(sourceRunId).isPresent()) {

            throw new ApiException(
                    HttpStatus.CONFLICT,
                    SOURCE_NOT_A_REVIEW,
                    "Actions can only be based on a review run."
            );
        }

        // --------------------------------------------------------------
        // Verify source status
        // --------------------------------------------------------------

        if (!SOURCE_STATUSES.contains(source.status())) {

            throw new ApiException(
                    HttpStatus.CONFLICT,
                    SOURCE_REVIEW_NOT_COMPLETED,
                    "Actions can only be based on a review run with status COMPLETED (this run is "
                            + source.status().name() + ")."
            );
        }

        // --------------------------------------------------------------
        // Verify inherited repository and PR context
        // --------------------------------------------------------------

        if (source.repoId() < 1 || source.prNumber() < 1) {

            throw new ApiException(
                    HttpStatus.CONFLICT,
                    SOURCE_HAS_NO_FINDINGS,
                    "The source review does not contain a valid repository "
                            + "and pull request context."
            );
        }

        // --------------------------------------------------------------
        // Verify validated review findings
        // --------------------------------------------------------------

        if (countFindings(source) == 0) {

            throw new ApiException(
                    HttpStatus.CONFLICT,
                    SOURCE_HAS_NO_FINDINGS,
                    "The review run has no validated findings to act on."
            );
        }

        // --------------------------------------------------------------
        // Create ACTION run
        // --------------------------------------------------------------

        /*
         * The repository method inserts:
         *
         * run_kind       = ACTION
         * status         = QUEUED
         * source_run_id  = sourceRunId
         *
         * V7 also enforces the source ownership relationship.
         */
        UUID runId = runs.insertQueuedAction(
                userId,
                source.repoId(),
                cleanGoal,
                source.prNumber(),
                props.maxSteps(),
                sourceRunId
        );

        // --------------------------------------------------------------
        // Submit to the existing AgentWorker
        // --------------------------------------------------------------

        try {

            worker.submit(runId);

        } catch (RejectedExecutionException e) {

            /*
             * The queue is full or the worker is shutting down.
             *
             * The queued database row must not remain stranded.
             * Mark it terminal with AGENT_BUSY.
             */
            try {

                runs.failQueued(
                        runId,
                        userId,
                        AgentErrorCode.AGENT_BUSY
                );

            } catch (RuntimeException updateFailure) {

                log.warn(
                        "Action run {} could not be marked AGENT_BUSY: {}",
                        runId,
                        updateFailure.getClass().getSimpleName()
                );
            }

            throw new ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    AGENT_BUSY,
                    "The agent queue is full. Please try again later."
            );
        }

        // --------------------------------------------------------------
        // Return newly created run
        // --------------------------------------------------------------

        return runs.findRun(
                        runId,
                        userId
                )
                .orElseThrow(() -> new IllegalStateException(
                        "Queued action run could not be read after submission."
                ));
    }

    // ------------------------------------------------------------------
    // Validate report findings
    // ------------------------------------------------------------------

    /**
     * Returns the number of findings in the persisted review report.
     *
     * <p>Malformed JSON, an absent report, an absent findings list,
     * or null finding entries are treated as an invalid report.
     */
    private int countFindings(
            AgentRunRepository.RunRow source
    ) {

        if (source.resultJson() == null
                || source.resultJson().isBlank()) {

            return 0;
        }

        try {

            ReviewReport report = json.readValue(
                    source.resultJson(),
                    ReviewReport.class
            );

            if (report == null
                    || report.findings() == null
                    || report.findings().isEmpty()) {

                return 0;
            }

            /*
             * A validated report must not contain null finding entries.
             * Reject malformed data instead of passing it downstream.
             */
            if (report.findings().stream().anyMatch(Objects::isNull)) {
                return 0;
            }

            return report.findings().size();

        } catch (RuntimeException e) {

            log.warn(
                    "Could not validate source report for run {}: {}",
                    source.id(),
                    e.getClass().getSimpleName()
            );

            return 0;
        }
    }
}