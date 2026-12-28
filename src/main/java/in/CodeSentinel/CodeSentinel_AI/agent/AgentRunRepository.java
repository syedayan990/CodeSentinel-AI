
package in.CodeSentinel.CodeSentinel_AI.agent;

import in.CodeSentinel.CodeSentinel_AI.agent.review.ReviewReport;
import in.CodeSentinel.CodeSentinel_AI.guard.TaintLabel;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Persistence for {@code agent_runs} and {@code agent_steps}
 * (V5, worker leases from V6, action runs from V7).
 *
 * <p>Reads are scoped to the authenticated user. Run execution is scoped
 * to the owning worker: a run is claimed (QUEUED -> RUNNING) by one
 * conditional UPDATE that sets {@code worker_id} and a lease, and every
 * later write for it (lease renewal, steps, terminal status) is conditional
 * on that worker still owning the RUNNING run.
 *
 * <p>Writes that must change exactly one row check the row count.
 *
 * <p>Every write runs in its own short REQUIRES_NEW transaction and touches
 * {@code agent_runs} before {@code agent_steps} (the same lock order everywhere).
 * No transaction spans a GitHub or model request.
 *
 * <p>Callers must not hold their own lock on an {@code agent_runs} row while
 * calling a writer here: the REQUIRES_NEW transaction would wait for the
 * suspended outer one forever.
 *
 * <p>Lease times use the database clock ({@code now()}), never the application
 * clock, so instances with skewed clocks agree on expiry.
 *
 * <p>Fencing: every worker-owned statement (renew, load for work, record a step,
 * complete a step, finish) also requires {@code lease_expires_at > now()}.
 * Part 9's {@link #recordTaint} is fenced the same way but compares the lease with
 * {@code clock_timestamp()}, the real time of the statement.
 */
@Repository
public class AgentRunRepository {

    /**
     * Keys allowed in {@code agent_steps.input}; anything else is refused
     * before it reaches the database.
     */
    static final Set<String> STEP_INPUT_KEYS = Set.of(
            "prNumber",
            "path",
            "pathValid",
            "pathLength",
            "startLine",
            "endLine",
            "queryLength",
            "queryHash",
            "actionType",
            "titleLength",
            "bodyLength"
    );

    private static final int MAX_INPUT_STRING = AgentGuards.MAX_PATH_CHARS;
    private static final int MAX_GOAL = 500;
    private static final int MAX_MODEL = 100;
    private static final int MAX_WORKER_ID = 100;

    private static final String FIND_OWNED_REPO =
            "SELECT id, full_name, status, last_indexed_sha " +
                    "FROM repos WHERE id = ? AND user_id = ? AND status <> 'DISCONNECTED'";   // Phase K

    private static final String INSERT_RUN = """
            INSERT INTO agent_runs (
                id, user_id, repo_id, goal, pr_number, status, max_steps
            )
            VALUES (?, ?, ?, ?, ?, 'QUEUED', ?)
            """;

    /** Part 10 (V9): a review run with its own token budget (8000..1000000, checked by the database too). */
    private static final String INSERT_RUN_WITH_BUDGET = """
            INSERT INTO agent_runs (
                id, user_id, repo_id, goal, pr_number, status, max_steps, token_budget
            )
            VALUES (?, ?, ?, ?, ?, 'QUEUED', ?, ?)
            """;

    private static final String FIND_TOKEN_BUDGET =
            "SELECT token_budget FROM agent_runs WHERE id = ?";

    /**
     * Part 10: the tokens a RUNNING run has spent so far, written after every settled model call by the owning
     * worker only (fenced by worker and unexpired lease). Recovery leaves total_tokens untouched, so a worker
     * crash never loses usage that was already recorded.
     */
    private static final String RECORD_TOKENS = """
            UPDATE agent_runs
            SET total_tokens = ?
            WHERE id = ?
              AND worker_id = ?
              AND status = 'RUNNING'
              AND lease_expires_at > now()
            """;

    /**
     * Part 8: inserts a new ACTION run based on a completed REVIEW run.
     * <p>
     * run_kind must explicitly be ACTION because V7 defaults it to REVIEW.
     * V7 foreign keys validate source ownership, repository, kind and status.
     * <p>
     * Part 10: the action run inherits the source review's token_budget (a fresh cap of the same size, or NULL
     * when the review used the configured default). The value is copied from the source row IN THE SAME
     * STATEMENT, so it cannot drift from a separate read; the owner filter makes a foreign or missing source
     * insert nothing.
     */
    private static final String INSERT_ACTION_RUN = """
            INSERT INTO agent_runs (
                id, user_id, repo_id, goal, pr_number,
                status, run_kind, max_steps, source_run_id, token_budget
            )
            SELECT ?, ?, ?, ?, ?, 'QUEUED', 'ACTION', ?, src.id, src.token_budget
            FROM agent_runs src
            WHERE src.id = ?
              AND src.user_id = ?
            """;

    /**
     * The review run an ACTION run is based on.
     */
    private static final String FIND_SOURCE_RUN_ID =
            "SELECT source_run_id FROM agent_runs WHERE id = ?";

    /**
     * Part 9 (V8): adds taint labels to the RUNNING run this worker owns, as a sorted set union.
     * <p>
     * The lease is checked against clock_timestamp() (the real time of this statement), not now().
     * ARRAY(subquery) always yields a canonical one-dimensional array starting at index 1
     * (chk_agent_runs_taint_labels_shape).
     */
    static final String RECORD_TAINT = """
            UPDATE agent_runs
            SET taint_labels = ARRAY(
                    SELECT DISTINCT l
                    FROM unnest(taint_labels || string_to_array(?, ',')) AS l
                    ORDER BY l
                )
            WHERE id = ?
              AND worker_id = ?
              AND status = 'RUNNING'
              AND lease_expires_at > clock_timestamp()
            """;

    /**
     * Part 9: the run's taint labels, only for the run's owner.
     */
    static final String FIND_TAINT = """
            SELECT taint_labels
            FROM agent_runs
            WHERE id = ?
              AND user_id = ?
            """;

    private static final String CLAIM_QUEUED = """
            UPDATE agent_runs
            SET status = 'RUNNING',
                worker_id = ?,
                lease_expires_at = now() + make_interval(secs => ?),
                started_at = now(),
                model = ?
            WHERE id = ? AND status = 'QUEUED'
            """;

    private static final String RENEW_LEASE = """
            UPDATE agent_runs
            SET lease_expires_at = now() + make_interval(secs => ?)
            WHERE id = ?
              AND worker_id = ?
              AND status = 'RUNNING'
              AND lease_expires_at > now()
            """;

    private static final String FINISH_OWNED = """
            UPDATE agent_runs
            SET status = ?,
                finished_at = now(),
                total_tokens = ?,
                result = ?::jsonb,
                error_code = ?,
                lease_expires_at = NULL
            WHERE id = ?
              AND worker_id = ?
              AND status = 'RUNNING'
              AND lease_expires_at > now()
            """;

    private static final String FAIL_QUEUED = """
            UPDATE agent_runs
            SET status = 'FAILED',
                finished_at = now(),
                error_code = ?
            WHERE id = ?
              AND user_id = ?
              AND status = 'QUEUED'
            """;

    private static final String EXPIRE_QUEUED = """
            UPDATE agent_runs
            SET status = 'FAILED',
                finished_at = now(),
                error_code = 'QUEUE_TIMEOUT'
            WHERE status = 'QUEUED'
              AND created_at < now() - make_interval(secs => ?)
            """;

    private static final String FIND_QUEUED_OLDER_THAN = """
            SELECT id
            FROM agent_runs
            WHERE status = 'QUEUED'
              AND created_at < now() - make_interval(secs => ?)
            ORDER BY created_at
            LIMIT ?
            """;

    /**
     * One statement: lock up to N RUNNING runs whose lease has expired,
     * mark their STARTED steps INTERRUPTED and the runs FAILED/WORKER_LOST,
     * recording the recovering worker.
     * <p>
     * Expired runs are not re-executed: their model and tool work is partly
     * spent and their step numbers are already used.
     */
    private static final String RECOVER_EXPIRED = """
            WITH expired AS (
                SELECT id
                FROM agent_runs
                WHERE status = 'RUNNING'
                  AND (lease_expires_at IS NULL OR lease_expires_at < now())
                ORDER BY lease_expires_at NULLS FIRST
                LIMIT ?
                FOR UPDATE SKIP LOCKED
            ),
            interrupted AS (
                UPDATE agent_steps s
                SET status = 'INTERRUPTED'
                FROM expired e
                WHERE s.run_id = e.id
                  AND s.status = 'STARTED'
                RETURNING s.run_id
            )
            UPDATE agent_runs r
            SET status = 'FAILED',
                finished_at = now(),
                error_code = 'WORKER_LOST',
                worker_id = ?,
                lease_expires_at = NULL
            FROM expired e
            WHERE r.id = e.id
            RETURNING r.id
            """;

    private static final String FIND_RUN = """
            SELECT id, user_id, repo_id, goal, pr_number,
                   status, max_steps, steps_used, total_tokens, model,
                   result::text AS result_json,
                   error_code, created_at, started_at, finished_at
            FROM agent_runs
            WHERE id = ? AND user_id = ?
            """;

    private static final String FIND_RUN_FOR_WORKER = """
            SELECT id, user_id, repo_id, goal, pr_number,
                   status, max_steps, steps_used, total_tokens, model,
                   result::text AS result_json,
                   error_code, created_at, started_at, finished_at
            FROM agent_runs
            WHERE id = ?
              AND worker_id = ?
              AND status = 'RUNNING'
              AND lease_expires_at > now()
            """;

    private static final String FIND_STEPS = """
            SELECT s.id, s.step_no, s.tool,
                   s.input::text AS input_json,
                   s.status, s.output_chars, s.error_code,
                   s.started_at, s.duration_ms
            FROM agent_steps s
            JOIN agent_runs r ON r.id = s.run_id
            WHERE s.run_id = ? AND r.user_id = ?
            ORDER BY s.step_no
            """;

    /**
     * Also enforces step_no <= max_steps (chk_agent_runs_steps_used)
     * and current ownership of the RUNNING run.
     */
    private static final String RECORD_STEP_USED = """
            UPDATE agent_runs
            SET steps_used = GREATEST(steps_used, ?)
            WHERE id = ?
              AND user_id = ?
              AND worker_id = ?
              AND status = 'RUNNING'
              AND lease_expires_at > now()
            """;

    private static final String INSERT_STEP = """
            INSERT INTO agent_steps (
                run_id, step_no, tool, input, status, started_at
            )
            VALUES (?, ?, ?, ?::jsonb, 'STARTED', now())
            RETURNING id
            """;

    private static final String COMPLETE_STEP = """
            UPDATE agent_steps s
            SET status = ?,
                output_chars = ?,
                error_code = ?,
                duration_ms = ?
            WHERE s.id = ?
              AND s.run_id = ?
              AND s.status = 'STARTED'
              AND EXISTS (
                  SELECT 1
                  FROM agent_runs r
                  WHERE r.id = s.run_id
                    AND r.worker_id = ?
                    AND r.status = 'RUNNING'
                    AND r.lease_expires_at > now()
              )
            """;

    public record RepoRef(
            long id,
            String fullName,
            String status,
            String lastIndexedSha
    ) {
    }

    public record RunRow(
            UUID id,
            long userId,
            long repoId,
            String goal,
            int prNumber,
            AgentRunStatus status,
            int maxSteps,
            int stepsUsed,
            Integer totalTokens,
            String model,
            String resultJson,
            String errorCode,
            Instant createdAt,
            Instant startedAt,
            Instant finishedAt
    ) {
    }

    /**
     * outputChars and durationMs are null until the step completes.
     */
    public record StepRow(
            long id,
            int stepNo,
            String tool,
            String inputJson,
            AgentStepStatus status,
            Integer outputChars,
            String errorCode,
            Instant startedAt,
            Integer durationMs
    ) {
    }

    private static final RowMapper<RunRow> RUN_MAPPER = (rs, n) -> new RunRow(
            rs.getObject("id", UUID.class),
            rs.getLong("user_id"),
            rs.getLong("repo_id"),
            rs.getString("goal"),
            rs.getInt("pr_number"),
            AgentRunStatus.valueOf(rs.getString("status")),
            rs.getInt("max_steps"),
            rs.getInt("steps_used"),
            rs.getObject("total_tokens", Integer.class),
            rs.getString("model"),
            rs.getString("result_json"),
            rs.getString("error_code"),
            instant(rs, "created_at"),
            instant(rs, "started_at"),
            instant(rs, "finished_at")
    );

    private static final RowMapper<StepRow> STEP_MAPPER = (rs, n) -> new StepRow(
            rs.getLong("id"),
            rs.getInt("step_no"),
            rs.getString("tool"),
            rs.getString("input_json"),
            AgentStepStatus.valueOf(rs.getString("status")),
            rs.getObject("output_chars", Integer.class),
            rs.getString("error_code"),
            instant(rs, "started_at"),
            rs.getObject("duration_ms", Integer.class)
    );

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final TransactionTemplate requiresNew;

    public AgentRunRepository(
            JdbcTemplate jdbc,
            JsonMapper json,
            PlatformTransactionManager transactionManager
    ) {
        this.jdbc = jdbc;
        this.json = json;

        this.requiresNew = new TransactionTemplate(transactionManager);
        this.requiresNew.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW
        );
        this.requiresNew.setTimeout(30);
    }

    // ------------------------------------------------------------------
    // Repositories
    // ------------------------------------------------------------------

    /**
     * The repository only when it belongs to userId.
     */
    // ------------------------------------------------------------------
    // Phase K: list and cancel
    // ------------------------------------------------------------------

    /** Summary of a run for lists: numbers, states and times only (no goal, prompt, code or model output). */
    public record RunSummary(UUID id, long repoId, String kind, int prNumber, AgentRunStatus status, int stepsUsed,
                             int maxSteps, Integer totalTokens, String errorCode, Instant createdAt,
                             Instant startedAt, Instant finishedAt) {
    }

    private static final String SUMMARY_WHERE = """
            FROM agent_runs r
            JOIN repos p ON p.id = r.repo_id AND p.user_id = r.user_id
            WHERE r.user_id = ?
              AND p.status <> 'DISCONNECTED'
              AND (CAST(? AS BIGINT) IS NULL OR r.repo_id = ?)
              AND (CAST(? AS VARCHAR) IS NULL OR r.status = ?)
            """;

    private static final String LIST_SUMMARIES = """
            SELECT r.id, r.repo_id, r.run_kind, r.pr_number, r.status, r.steps_used, r.max_steps, r.total_tokens,
                   r.error_code, r.created_at, r.started_at, r.finished_at
            """ + SUMMARY_WHERE + """
            ORDER BY r.created_at DESC, r.id DESC
            LIMIT ? OFFSET ?
            """;

    private static final String COUNT_SUMMARIES = "SELECT count(*) " + SUMMARY_WHERE;

    /** QUEUED or RUNNING -> CANCELLED (the worker's lease renewal and result write then no longer match). */
    private static final String CANCEL_ACTIVE = """
            WITH cancelled AS (
                UPDATE agent_runs
                SET status = 'CANCELLED',
                    finished_at = now(),
                    error_code = 'CANCELLED_BY_USER',
                    lease_expires_at = NULL
                WHERE id = ? AND user_id = ? AND status IN ('QUEUED', 'RUNNING')
                RETURNING id
            )
            UPDATE agent_steps s
            SET status = 'INTERRUPTED'
            FROM cancelled c
            WHERE s.run_id = c.id AND s.status = 'STARTED'
            RETURNING s.run_id
            """;

    private static final String CANCELLED_NOW = """
            SELECT status FROM agent_runs WHERE id = ? AND user_id = ?
            """;

    /** The user's runs, newest first, optionally of one repository and/or in one status. */
    public List<RunSummary> listSummaries(long userId, Long repoId, AgentRunStatus status, int limit, int offset) {
        String s = status == null ? null : status.name();
        return jdbc.query(LIST_SUMMARIES, (rs, n) -> new RunSummary(
                rs.getObject("id", UUID.class),
                rs.getLong("repo_id"),
                rs.getString("run_kind"),
                rs.getInt("pr_number"),
                AgentRunStatus.valueOf(rs.getString("status")),
                rs.getInt("steps_used"),
                rs.getInt("max_steps"),
                (Integer) rs.getObject("total_tokens"),
                rs.getString("error_code"),
                instant(rs, "created_at"),
                instant(rs, "started_at"),
                instant(rs, "finished_at")), userId, repoId, repoId, s, s, limit, offset);
    }

    private static final String FIND_SUMMARY = """
            SELECT r.id, r.repo_id, r.run_kind, r.pr_number, r.status, r.steps_used, r.max_steps, r.total_tokens,
                   r.error_code, r.created_at, r.started_at, r.finished_at
            FROM agent_runs r
            JOIN repos p ON p.id = r.repo_id AND p.user_id = r.user_id
            WHERE r.id = ? AND r.user_id = ? AND p.status <> 'DISCONNECTED'
            """;

    /** One run of the user as a summary; empty for another user's run or a disconnected repository. */
    public Optional<RunSummary> findSummary(long userId, UUID runId) {
        return jdbc.query(FIND_SUMMARY, (rs, n) -> new RunSummary(
                rs.getObject("id", UUID.class),
                rs.getLong("repo_id"),
                rs.getString("run_kind"),
                rs.getInt("pr_number"),
                AgentRunStatus.valueOf(rs.getString("status")),
                rs.getInt("steps_used"),
                rs.getInt("max_steps"),
                (Integer) rs.getObject("total_tokens"),
                rs.getString("error_code"),
                instant(rs, "created_at"),
                instant(rs, "started_at"),
                instant(rs, "finished_at")), runId, userId).stream().findFirst();
    }

    public long countSummaries(long userId, Long repoId, AgentRunStatus status) {
        String s = status == null ? null : status.name();
        Long n = jdbc.queryForObject(COUNT_SUMMARIES, Long.class, userId, repoId, repoId, s, s);
        return n == null ? 0 : n;
    }

    /**
     * Cancels a QUEUED or RUNNING run of the user (its STARTED steps become INTERRUPTED) in one statement.
     *
     * @return true when this call cancelled it
     */
    public boolean cancelActive(UUID runId, long userId) {
        // the CTE cancels the run even when it has no STARTED step; check the outcome by reading the status back
        jdbc.query(CANCEL_ACTIVE, rs -> null, runId, userId);
        List<String> status = jdbc.queryForList(CANCELLED_NOW, String.class, runId, userId);
        return !status.isEmpty() && "CANCELLED".equals(status.get(0));
    }

    public Optional<RepoRef> findOwnedRepo(long userId, long repoId) {
        return jdbc.query(
                FIND_OWNED_REPO,
                (rs, n) -> new RepoRef(
                        rs.getLong("id"),
                        rs.getString("full_name"),
                        rs.getString("status"),
                        rs.getString("last_indexed_sha")
                ),
                repoId,
                userId
        ).stream().findFirst();
    }

    // ------------------------------------------------------------------
    // Runs: creation and reads
    // ------------------------------------------------------------------

    /**
     * Inserts a QUEUED review run and returns its id.
     * Repository ownership is enforced by the V5 foreign key.
     */
    public UUID insertQueued(
            long userId,
            long repoId,
            String goal,
            int prNumber,
            int maxSteps
    ) {
        if (goal == null || goal.isBlank() || goal.length() > MAX_GOAL) {
            throw new IllegalArgumentException(
                    "goal must be 1-" + MAX_GOAL + " characters"
            );
        }

        if (prNumber < 1) {
            throw new IllegalArgumentException("prNumber must be positive");
        }

        if (maxSteps < 1
                || maxSteps > AgentProperties.ABSOLUTE_MAX_STEPS) {
            throw new IllegalArgumentException(
                    "maxSteps must be between 1 and "
                            + AgentProperties.ABSOLUTE_MAX_STEPS
            );
        }

        UUID id = UUID.randomUUID();

        requiresNew.executeWithoutResult(s ->
                expectOne(
                        jdbc.update(
                                INSERT_RUN,
                                id,
                                userId,
                                repoId,
                                goal,
                                prNumber,
                                maxSteps
                        ),
                        "insert run"
                )
        );

        return id;
    }

    /**
     * Part 10: {@link #insertQueued(long, long, String, int, int)} with the run's own token budget
     * ({@code null} = the configured {@code app.agent.max-total-tokens}).
     */
    public UUID insertQueued(
            long userId,
            long repoId,
            String goal,
            int prNumber,
            int maxSteps,
            Integer tokenBudget
    ) {
        if (tokenBudget == null) {
            return insertQueued(userId, repoId, goal, prNumber, maxSteps);
        }
        if (tokenBudget < TokenBudget.MIN_RUN_BUDGET || tokenBudget > TokenBudget.MAX_RUN_BUDGET) {
            throw new IllegalArgumentException("tokenBudget must be between " + TokenBudget.MIN_RUN_BUDGET
                    + " and " + TokenBudget.MAX_RUN_BUDGET);
        }
        if (goal == null || goal.isBlank() || goal.length() > MAX_GOAL) {
            throw new IllegalArgumentException("goal must be 1-" + MAX_GOAL + " characters");
        }
        if (prNumber < 1) {
            throw new IllegalArgumentException("prNumber must be positive");
        }
        if (maxSteps < 1 || maxSteps > AgentProperties.ABSOLUTE_MAX_STEPS) {
            throw new IllegalArgumentException("maxSteps must be between 1 and " + AgentProperties.ABSOLUTE_MAX_STEPS);
        }

        UUID id = UUID.randomUUID();
        requiresNew.executeWithoutResult(s -> expectOne(
                jdbc.update(INSERT_RUN_WITH_BUDGET, id, userId, repoId, goal, prNumber, maxSteps, tokenBudget),
                "insert run"));
        return id;
    }

    /** Part 10: the run's own token budget; empty when it uses the configured one (or the run is unknown). */
    public Optional<Integer> findTokenBudget(UUID runId) {
        if (runId == null) {
            return Optional.empty();
        }
        return jdbc.queryForList(FIND_TOKEN_BUDGET, Integer.class, runId).stream()
                .filter(Objects::nonNull)
                .findFirst();
    }

    /**
     * Part 10: records the tokens a RUNNING run has spent so far. Only the owning worker with an unexpired lease
     * can write; false means the run is no longer ours (nothing written).
     */
    public boolean recordTokensUsed(UUID runId, String workerId, int totalTokens) {
        checkWorker(workerId);
        if (totalTokens < 0) {
            throw new IllegalArgumentException("totalTokens must not be negative");
        }
        Integer rows = requiresNew.execute(s -> jdbc.update(RECORD_TOKENS, totalTokens, runId, workerId));
        return rows != null && rows == 1;
    }

    /**
     * Inserts a QUEUED ACTION run based on a completed REVIEW run.
     * <p>
     * V7 validates that the source run:
     * - belongs to the same user;
     * - belongs to the same repository;
     * - is a REVIEW run;
     * - has COMPLETED status.
     * <p>
     * run_kind is explicitly ACTION; V7 otherwise defaults it to REVIEW.
     * <p>
     * Part 10: token_budget is copied from the source review atomically (see INSERT_ACTION_RUN). A source that
     * does not exist or belongs to another user inserts no row ({@link IllegalStateException}).
     */
    public UUID insertQueuedAction(
            long userId,
            long repoId,
            String goal,
            int prNumber,
            int maxSteps,
            UUID sourceRunId
    ) {
        if (sourceRunId == null) {
            throw new IllegalArgumentException("sourceRunId required");
        }

        if (goal == null || goal.isBlank() || goal.length() > MAX_GOAL) {
            throw new IllegalArgumentException(
                    "goal must be 1-" + MAX_GOAL + " characters"
            );
        }

        if (prNumber < 1) {
            throw new IllegalArgumentException("prNumber must be positive");
        }

        if (maxSteps < 1
                || maxSteps > AgentProperties.ABSOLUTE_MAX_STEPS) {
            throw new IllegalArgumentException(
                    "maxSteps must be between 1 and "
                            + AgentProperties.ABSOLUTE_MAX_STEPS
            );
        }

        UUID id = UUID.randomUUID();

        requiresNew.executeWithoutResult(s ->
                expectOne(
                        jdbc.update(
                                INSERT_ACTION_RUN,
                                id,
                                userId,
                                repoId,
                                goal,
                                prNumber,
                                maxSteps,
                                sourceRunId,
                                userId
                        ),
                        "insert action run"
                )
        );

        return id;
    }

    /**
     * The review run an ACTION run is based on.
     * Empty for a review run or an unknown id.
     */
    public Optional<UUID> findSourceRunId(UUID runId) {
        return jdbc.queryForList(
                        FIND_SOURCE_RUN_ID,
                        UUID.class,
                        runId
                )
                .stream()
                .filter(java.util.Objects::nonNull)
                .findFirst();
    }

    // ------------------------------------------------------------------
    // Taint (Part 9, V8)
    // ------------------------------------------------------------------

    /**
     * Adds {@code labels} to the RUNNING run this worker owns (set union, sorted), in its own short
     * REQUIRES_NEW transaction.
     *
     * @return false when this worker no longer owns a RUNNING run with an unexpired lease (nothing is
     * written); the caller must then stop. An empty set writes nothing and returns true.
     */
    public boolean recordTaint(UUID runId, String workerId, Set<TaintLabel> labels) {
        Objects.requireNonNull(runId, "runId");
        checkWorker(workerId);
        Objects.requireNonNull(labels, "labels");

        if (labels.isEmpty()) {
            return true;
        }

        String csv = taintCsv(labels);

        Integer rows = requiresNew.execute(
                s -> jdbc.update(RECORD_TAINT, csv, runId, workerId)
        );

        return rows != null && rows == 1;
    }

    /**
     * The run's taint labels; empty for an unknown run or another user's run.
     * A stored value that is not a known label fails closed (IllegalStateException).
     */
    public Set<TaintLabel> findTaintLabels(UUID runId, long userId) {
        Objects.requireNonNull(runId, "runId");

        return jdbc.query(
                        FIND_TAINT,
                        (rs, n) -> parseTaintLabels(rs.getArray(1)),
                        runId,
                        userId
                )
                .stream()
                .findFirst()
                .orElse(Set.of());
    }

    /** Sorted, comma-separated enum names; every element must be non-null. */
    static String taintCsv(Set<TaintLabel> labels) {
        return labels.stream()
                .map(l -> Objects.requireNonNull(l, "taint label").name())
                .sorted()
                .collect(Collectors.joining(","));
    }

    static Set<TaintLabel> parseTaintLabels(java.sql.Array array) throws SQLException {
        if (array == null) {
            return Set.of();
        }
        Object raw = array.getArray();
        if (!(raw instanceof Object[] values)) {
            throw new IllegalStateException("taint_labels is not a one-dimensional text array");
        }
        EnumSet<TaintLabel> out = EnumSet.noneOf(TaintLabel.class);
        for (Object value : values) {
            if (!(value instanceof String name)) {
                throw new IllegalStateException("taint_labels contains a non-text or NULL element");
            }
            try {
                out.add(TaintLabel.valueOf(name));
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("taint_labels contains an unknown label", e);
            }
        }
        return Collections.unmodifiableSet(out);
    }

    public Optional<RunRow> findRun(UUID runId, long userId) {
        return jdbc.query(
                FIND_RUN,
                RUN_MAPPER,
                runId,
                userId
        ).stream().findFirst();
    }

    /**
     * Steps of the run in order; empty for a missing or foreign run.
     */
    public List<StepRow> findSteps(UUID runId, long userId) {
        return jdbc.query(FIND_STEPS, STEP_MAPPER, runId, userId);
    }

    // ------------------------------------------------------------------
    // Runs: worker ownership
    // ------------------------------------------------------------------

    /**
     * QUEUED -> RUNNING for workerId with a lease.
     * Atomic: when several workers try the same run, exactly one gets true.
     */
    public boolean claimQueued(
            UUID runId,
            String workerId,
            Duration lease,
            String model
    ) {
        checkWorker(workerId);

        if (model != null && model.length() > MAX_MODEL) {
            throw new IllegalArgumentException("model name too long");
        }

        double secs = leaseSeconds(lease);

        Integer rows = requiresNew.execute(
                s -> jdbc.update(
                        CLAIM_QUEUED,
                        workerId,
                        secs,
                        model,
                        runId
                )
        );

        return rows != null && rows == 1;
    }

    /**
     * Extends the lease.
     * False means this worker no longer owns a RUNNING run and must stop.
     */
    public boolean renewLease(
            UUID runId,
            String workerId,
            Duration lease
    ) {
        checkWorker(workerId);

        double secs = leaseSeconds(lease);

        Integer rows = requiresNew.execute(
                s -> jdbc.update(RENEW_LEASE, secs, runId, workerId)
        );

        return rows != null && rows == 1;
    }

    /**
     * The RUNNING run owned by workerId, for execution.
     */
    public Optional<RunRow> findRunForWorker(
            UUID runId,
            String workerId
    ) {
        return jdbc.query(
                FIND_RUN_FOR_WORKER,
                RUN_MAPPER,
                runId,
                workerId
        ).stream().findFirst();
    }

    /**
     * RUNNING -> terminal (including INCOMPLETE), only by the owning worker.
     * <p>
     * The result is the validated report only. A raw model response, diff
     * or source can never be stored here.
     *
     * @return false when this worker no longer owns the RUNNING run
     */
    public boolean finishOwned(
            UUID runId,
            String workerId,
            AgentRunStatus status,
            Integer totalTokens,
            ReviewReport result,
            AgentErrorCode errorCode
    ) {
        checkWorker(workerId);

        if (status == null || !status.terminal()) {
            throw new IllegalArgumentException(
                    "finish requires a terminal status"
            );
        }

        if (totalTokens != null && totalTokens < 0) {
            throw new IllegalArgumentException(
                    "totalTokens must not be negative"
            );
        }

        String resultJson = result == null
                ? null
                : json.writeValueAsString(result);

        Integer rows = requiresNew.execute(
                s -> jdbc.update(
                        FINISH_OWNED,
                        status.name(),
                        totalTokens,
                        resultJson,
                        errorCode == null ? null : errorCode.name(),
                        runId,
                        workerId
                )
        );

        return rows != null && rows == 1;
    }

    /**
     * QUEUED -> FAILED for a run that never started.
     * <p>
     * False when the run is no longer QUEUED, for example because a worker
     * claimed it first.
     */
    public boolean failQueued(
            UUID runId,
            long userId,
            AgentErrorCode errorCode
    ) {
        if (errorCode == null) {
            throw new IllegalArgumentException("errorCode required");
        }

        Integer rows = requiresNew.execute(
                s -> jdbc.update(
                        FAIL_QUEUED,
                        errorCode.name(),
                        runId,
                        userId
                )
        );

        return rows != null && rows == 1;
    }

    /**
     * QUEUED runs older than age.
     * Candidates whose original instance may have died before claiming.
     */
    public List<UUID> findQueuedOlderThan(Duration age, int limit) {
        return jdbc.queryForList(
                FIND_QUEUED_OLDER_THAN,
                UUID.class,
                seconds(age),
                Math.max(0, limit)
        );
    }

    /**
     * Fails QUEUED runs no worker claimed within age.
     */
    public int expireQueued(Duration age) {
        Integer rows = requiresNew.execute(
                s -> jdbc.update(EXPIRE_QUEUED, seconds(age))
        );

        return rows == null ? 0 : rows;
    }

    /**
     * Finalizes up to limit RUNNING runs whose lease expired.
     */
    public List<UUID> recoverExpired(String workerId, int limit) {
        checkWorker(workerId);

        List<UUID> ids = requiresNew.execute(
                s -> jdbc.queryForList(
                        RECOVER_EXPIRED,
                        UUID.class,
                        Math.max(0, limit),
                        workerId
                )
        );

        return ids == null ? List.of() : ids;
    }

    // ------------------------------------------------------------------
    // Steps
    // ------------------------------------------------------------------

    /**
     * Durably records a STARTED step and raises steps_used.
     * <p>
     * Fails unless the run is RUNNING, owned by userId and still leased
     * by workerId. The database also refuses a step number above max_steps.
     * <p>
     * Output metrics stay NULL.
     *
     * @param input allowlisted, non-secret metadata only
     * @return the step row id, used to complete the same row
     */
    public long startStep(
            UUID runId,
            long userId,
            String workerId,
            int stepNo,
            String tool,
            Map<String, Object> input
    ) {
        checkWorker(workerId);

        if (stepNo < 1
                || stepNo > AgentProperties.ABSOLUTE_MAX_STEPS) {
            throw new IllegalArgumentException("stepNo out of range");
        }

        if (tool == null || tool.isBlank() || tool.length() > 50) {
            throw new IllegalArgumentException("invalid tool name");
        }

        String inputJson = json.writeValueAsString(checkInput(input));

        Long id = requiresNew.execute(s -> {
            expectOne(
                    jdbc.update(
                            RECORD_STEP_USED,
                            stepNo,
                            runId,
                            userId,
                            workerId
                    ),
                    "record step on an owned RUNNING run"
            );

            return jdbc.queryForObject(
                    INSERT_STEP,
                    Long.class,
                    runId,
                    stepNo,
                    tool,
                    inputJson
            );
        });

        if (id == null) {
            throw new IllegalStateException("step insert returned no id");
        }

        return id;
    }

    /**
     * STARTED -> terminal, updating the same row.
     * Only while workerId owns the RUNNING run.
     * Only the size of the tool output is stored.
     */
    public void completeStep(
            long stepId,
            UUID runId,
            String workerId,
            AgentStepStatus status,
            Integer outputChars,
            AgentErrorCode errorCode,
            long durationMs
    ) {
        checkWorker(workerId);

        if (status == null || !status.terminal()) {
            throw new IllegalArgumentException(
                    "completeStep requires a terminal status"
            );
        }

        if (outputChars != null && outputChars < 0) {
            throw new IllegalArgumentException(
                    "outputChars must not be negative"
            );
        }

        int duration = (int) Math.max(
                0,
                Math.min(durationMs, Integer.MAX_VALUE)
        );

        requiresNew.executeWithoutResult(s ->
                expectOne(
                        jdbc.update(
                                COMPLETE_STEP,
                                status.name(),
                                outputChars,
                                errorCode == null ? null : errorCode.name(),
                                duration,
                                stepId,
                                runId,
                                workerId
                        ),
                        "complete STARTED step"
                )
        );
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    static Map<String, Object> checkInput(Map<String, Object> input) {
        Map<String, Object> copy = Map.copyOf(
                input == null ? Map.of() : input
        );

        for (Map.Entry<String, Object> e : copy.entrySet()) {
            if (!STEP_INPUT_KEYS.contains(e.getKey())) {
                throw new IllegalArgumentException(
                        "step input key not allowed: " + e.getKey()
                );
            }

            Object value = e.getValue();

            boolean ok =
                    value instanceof Integer
                            || value instanceof Long
                            || value instanceof Boolean
                            || value instanceof String str
                            && str.length() <= MAX_INPUT_STRING
                            && str.indexOf('\u0000') < 0;

            if (!ok) {
                throw new IllegalArgumentException(
                        "step input value not allowed for key: " + e.getKey()
                );
            }
        }

        return copy;
    }

    private static void checkWorker(String workerId) {
        if (workerId == null
                || workerId.isBlank()
                || workerId.length() > MAX_WORKER_ID) {
            throw new IllegalArgumentException("invalid worker id");
        }
    }

    private static double leaseSeconds(Duration lease) {
        if (lease == null || lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("lease must be positive");
        }

        return lease.toMillis() / 1000.0;
    }

    private static double seconds(Duration duration) {
        if (duration == null || duration.isNegative()) {
            throw new IllegalArgumentException(
                    "duration must not be negative"
            );
        }

        return duration.toMillis() / 1000.0;
    }

    private static void expectOne(int rows, String what) {
        if (rows != 1) {
            throw new IllegalStateException(
                    "Expected exactly one row for "
                            + what
                            + " but updated "
                            + rows
            );
        }
    }

    private static Instant instant(
            ResultSet rs,
            String column
    ) throws SQLException {
        Timestamp timestamp = rs.getTimestamp(column);

        return timestamp == null
                ? null
                : timestamp.toInstant();
    }
}
