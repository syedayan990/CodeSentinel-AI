package in.CodeSentinel.CodeSentinel_AI.agent;

import in.CodeSentinel.CodeSentinel_AI.budget.DailyTokenLedger;
import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.Objects;
import in.CodeSentinel.CodeSentinel_AI.guard.GuardClassifier;
import in.CodeSentinel.CodeSentinel_AI.guard.InputGuard;
import in.CodeSentinel.CodeSentinel_AI.guard.TaintLabel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

/**
 * Entry point for agent runs (Step 7).
 *
 * <p>{@link #start} validates everything that can be checked without paid or network work: the goal, the PR
 * number (explicit, or a single unambiguous reference in the goal), the step limit against the configured
 * {@code hardMaxSteps}, that the repository belongs to the authenticated user, and that it is READY. It then
 * creates the QUEUED run (committed) BEFORE handing it to the {@link AgentWorker}. When the worker rejects it
 * (pool and queue full), the still-unclaimed run is marked FAILED/AGENT_BUSY and the caller gets 503.
 *
 * <p>Execution (QUEUED -> RUNNING -> terminal) happens on the worker: {@link AgentWorker} claims and leases
 * the run and {@link AgentReviewer} runs the review. Identity always comes from the caller (the verified
 * JWT), never from request data.
 */
@Service
public class AgentRunService {

    private static final Logger log = LoggerFactory.getLogger(AgentRunService.class);
    public static final int MAX_GOAL = 500;
    public static final int MAX_PR_NUMBER = 999_999_999;

    public record RunDetails(AgentRunRepository.RunRow run, List<AgentRunRepository.StepRow> steps) {
    }

    private final AgentRunRepository runs;
    private final AgentProperties props;
    private final AgentWorker worker;

    /** Part 10: early refusal when the owner's daily budget is already used up (each model call still reserves). */
    private final DailyTokenLedger ledger;

    /** Phase O1: the optional input-guard classifier (off by default); null in unit tests. */
    private GuardClassifier guardClassifier;

    @Autowired(required = false)
    void guardClassifier(GuardClassifier classifier) {
        this.guardClassifier = classifier;
    }

    /** Without daily accounting (unit tests that do not exercise it). */
    public AgentRunService(AgentRunRepository runs, AgentProperties props, AgentWorker worker) {
        this(runs, props, worker, DailyTokenLedger.DISABLED);
    }

    @Autowired
    public AgentRunService(AgentRunRepository runs, AgentProperties props, AgentWorker worker,
                           DailyTokenLedger ledger) {
        this.runs = runs;
        this.props = props;
        this.worker = worker;
        this.ledger = Objects.requireNonNull(ledger, "ledger");
    }

    /** Validates and queues a run; returns it as stored (QUEUED, or already further along). */
    public AgentRunRepository.RunRow start(long userId, long repoId, String goal, Integer prNumber, Integer maxSteps) {
        return start(userId, repoId, goal, prNumber, maxSteps, null);
    }

    /**
     * Part 10: {@code maxTokens} = this run's own token budget, {@link TokenBudget#MIN_RUN_BUDGET} up to the
     * configured {@code app.agent.max-total-tokens}; null = the configured budget.
     */
    public AgentRunRepository.RunRow start(long userId, long repoId, String goal, Integer prNumber, Integer maxSteps,
                                           Integer maxTokens) {
        if (userId < 1) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Authentication token is invalid.");
        }
        if (repoId < 1) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REPOSITORY", "A valid repository id is required.");
        }
        String cleanGoal = goal == null ? "" : goal.strip();
        if (cleanGoal.isEmpty() || cleanGoal.length() > MAX_GOAL) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_GOAL",
                    "The goal must be between 1 and " + MAX_GOAL + " characters.");
        }
        // Part 9: a review run is read-only, so only the always-blocked injection categories apply.
        InputGuard.checkGoal(cleanGoal, false);
        if (guardClassifier != null) {
            guardClassifier.check(cleanGoal, userId, "goal");          // Phase O1: off by default
        }
        if (maxTokens != null && (maxTokens < TokenBudget.MIN_RUN_BUDGET || maxTokens > props.maxTotalTokens())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_TOKEN_BUDGET", "maxTokens must be between "
                    + TokenBudget.MIN_RUN_BUDGET + " and " + props.maxTotalTokens() + ".");
        }
        int pr = resolvePrNumber(cleanGoal, prNumber);
        int steps = resolveMaxSteps(maxSteps);
        // Part 10: refuse early (429) when nothing is left today; every model call of the run still reserves
        ledger.requireAvailable(userId);

        AgentRunRepository.RepoRef repo = runs.findOwnedRepo(userId, repoId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "REPO_NOT_FOUND", "Repository not found."));
        if (!"READY".equals(repo.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "REPO_NOT_READY",
                    "The repository must be indexed before an agent review can run.");
        }

        UUID runId = maxTokens == null
                ? runs.insertQueued(userId, repoId, cleanGoal, pr, steps)
                : runs.insertQueued(userId, repoId, cleanGoal, pr, steps, maxTokens);
        try {
            worker.submit(runId);
        } catch (RejectedExecutionException e) {
            try {
                runs.failQueued(runId, userId, AgentErrorCode.AGENT_BUSY);
            } catch (RuntimeException ex) {
                log.warn("Agent run {} could not be marked AGENT_BUSY: {}", runId, ex.getClass().getSimpleName());
            }
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "AGENT_BUSY",
                    "The review queue is full. Please try again later.");
        }
        return runs.findRun(runId, userId).orElseThrow(() -> new IllegalStateException("queued run not readable"));
    }

    /** The run and its steps, only when the run belongs to {@code userId}. */
    public Optional<RunDetails> get(long userId, UUID runId) {
        if (runId == null) {
            return Optional.empty();
        }
        return runs.findRun(runId, userId).map(run -> new RunDetails(run, runs.findSteps(runId, userId)));
    }

    /**
     * Part 9: what untrusted content the run's model saw. Empty for a missing id, an unknown run or another
     * user's run (the query is scoped to {@code userId}).
     */
    public Set<TaintLabel> taintLabels(long userId, UUID runId) {
        if (runId == null || userId < 1) {
            return Set.of();
        }
        return runs.findTaintLabels(runId, userId);
    }

    int resolvePrNumber(String goal, Integer prNumber) {
        Optional<Integer> fromGoal = AgentGuards.extractPrNumber(goal);
        if (prNumber != null) {
            if (prNumber < 1 || prNumber > MAX_PR_NUMBER) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PR_NUMBER", "The PR number must be positive.");
            }
            if (fromGoal.isPresent() && !fromGoal.get().equals(prNumber)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "PR_NUMBER_MISMATCH",
                        "The goal refers to a different PR than prNumber.");
            }
            return prNumber;
        }
        return fromGoal.orElseThrow(() -> new ApiException(HttpStatus.BAD_REQUEST, "PR_NUMBER_REQUIRED",
                "Give prNumber, or name exactly one PR in the goal (for example \"Review PR #3\")."));
    }

    int resolveMaxSteps(Integer maxSteps) {
        int steps = maxSteps == null ? props.defaultMaxSteps() : maxSteps;
        if (steps < 1 || steps > props.hardMaxSteps()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_MAX_STEPS",
                    "maxSteps must be between 1 and " + props.hardMaxSteps() + ".");
        }
        return steps;
    }
}
