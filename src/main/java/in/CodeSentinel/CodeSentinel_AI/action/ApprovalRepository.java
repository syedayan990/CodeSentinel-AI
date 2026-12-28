package in.CodeSentinel.CodeSentinel_AI.action;

import in.CodeSentinel.CodeSentinel_AI.agent.AgentErrorCode;
import in.CodeSentinel.CodeSentinel_AI.agent.AgentRunStatus;
import in.CodeSentinel.CodeSentinel_AI.guard.OutputGuard.RiskFlag;
import in.CodeSentinel.CodeSentinel_AI.guard.RiskPolicy;
import in.CodeSentinel.CodeSentinel_AI.guard.TaintLabel;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * SQL repository for approvals and related agent-run status changes (V7).
 *
 * <p>Methods do not create transactions. ApprovalService and OutboxWorker
 * own the business transactions and call this repository inside them.
 *
 * <p>Lock order for approval decisions:
 * agent_runs -> approvals -> outbox.
 *
 * <p>Expiry and lease comparisons use the PostgreSQL database clock.
 * clock_timestamp() is intentional: unlike now(), it is not fixed at
 * the start of a potentially long-running transaction.
 */
@Repository
public class ApprovalRepository {

    private static final int MAX_LIST_LIMIT = 100;
    private static final int MAX_EXPIRY_BATCH = 500;

    private static final Duration MAX_APPROVAL_TTL =
            Duration.ofDays(30);

    public record ApprovalRow(
            UUID id,
            UUID runId,
            long userId,
            long repoId,
            String repoFullName,
            boolean repoPrivate,
            ActionType type,
            String title,
            Integer prNumber,
            String body,
            String payloadSha256,
            ApprovalStatus status,
            Long decidedBy,
            Instant decidedAt,
            Instant createdAt,
            Instant expiresAt,
            boolean expired,
            Set<TaintLabel> taintLabels,
            Set<RiskFlag> riskFlags
    ) {

        /**
         * Part 9: both sets are required (use empty sets) and are stored as immutable copies in enum order.
         */
        public ApprovalRow {
            taintLabels = immutable(taintLabels, TaintLabel.class, "taintLabels");
            riskFlags = immutable(riskFlags, RiskFlag.class, "riskFlags");
        }

        /**
         * Part 9: whether APPROVE needs the explicit {@code "acknowledgeRisks": true}
         * ({@link RiskPolicy}). UNTRUSTED_REPO_CONTENT alone does not; INJECTION_SUSPECTED, HIDDEN_TEXT or
         * any risk flag does. Normal human approval is required for every write regardless.
         */
        public boolean requiresRiskAcknowledgement() {
            return RiskPolicy.requiresAcknowledgement(taintLabels, riskFlags);
        }

        /**
         * Never prints the approval body, title, or payload.
         */
        @Override
        public String toString() {
            return "ApprovalRow[id=" + id
                    + ", runId=" + runId
                    + ", type=" + type
                    + ", status=" + status
                    + ", expired=" + expired
                    + "]";
        }
    }

    public record Expired(
            UUID id,
            UUID runId,
            long userId
    ) {
    }

    // ------------------------------------------------------------------
    // Common columns and reads
    // ------------------------------------------------------------------

    private static final String COLUMNS = """
            a.id,
            a.run_id,
            a.user_id,
            a.repo_id,
            r.full_name,
            r.is_private,
            a.action_type,
            a.title,
            a.pr_number,
            a.body,
            a.payload_sha256,
            a.status,
            a.decided_by,
            a.decided_at,
            a.created_at,
            a.expires_at,
            (a.expires_at <= clock_timestamp()) AS expired,
            a.taint_labels,
            a.risk_flags
            """;

    /**
     * User-scoped approval lookup (also the decision lock). Phase K: an approval of a DISCONNECTED repository is not
     * found, so it can no longer be approved (404 APPROVAL_NOT_FOUND); the expiry sweep cancels it later.
     */
    private static final String FIND = "SELECT " + COLUMNS + """
             FROM approvals a
             JOIN repos r
               ON r.id = a.repo_id
              AND r.user_id = a.user_id
            WHERE a.id = ?
              AND a.user_id = ?
              AND r.status <> 'DISCONNECTED'
            """;

    /**
     * Used only by the trusted outbox worker.
     * The approval ID comes from an outbox row.
     */
    private static final String FIND_FOR_EXECUTION = "SELECT " + COLUMNS + """
             FROM approvals a
             JOIN repos r
               ON r.id = a.repo_id
              AND r.user_id = a.user_id
            WHERE a.id = ?
            """;

    /**
     * Lock only the approval row.
     * <p>
     * ApprovalService must lock the corresponding agent_runs row
     * before calling this query.
     */
    private static final String LOCK_FOR_DECISION =
            FIND + " FOR UPDATE OF a";

    /**
     * User-scoped approval listing with optional status and run filters.
     */
    private static final String LIST = "SELECT " + COLUMNS + """
             FROM approvals a
             JOIN repos r
               ON r.id = a.repo_id
              AND r.user_id = a.user_id
            WHERE a.user_id = ?
              AND (CAST(? AS VARCHAR) IS NULL OR a.status = ?)
              AND (CAST(? AS UUID) IS NULL OR a.run_id = ?)
            ORDER BY a.created_at DESC, a.id DESC
            LIMIT ?
            """;

    /**
     * Lock the ACTION run first during a human approval decision.
     */
    private static final String LOCK_RUN_STATUS = """
            SELECT status
            FROM agent_runs
            WHERE id = ?
              AND user_id = ?
              AND run_kind = 'ACTION'
            FOR UPDATE
            """;

    // ------------------------------------------------------------------
    // Approval creation
    // ------------------------------------------------------------------

    /**
     * RUNNING -> WAITING_APPROVAL.
     * <p>
     * Only the current worker holding an unexpired lease may open
     * an approval for an ACTION run.
     * <p>
     * The approval insertion and this status change must be performed
     * inside the same transaction.
     */
    private static final String OPEN_RUN = """
            UPDATE agent_runs
            SET status = 'WAITING_APPROVAL',
                finished_at = clock_timestamp(),
                total_tokens = ?,
                result = NULL,
                error_code = NULL,
                lease_expires_at = NULL
            WHERE id = ?
              AND worker_id = ?
              AND status = 'RUNNING'
              AND run_kind = 'ACTION'
              AND source_run_id IS NOT NULL
              AND lease_expires_at > clock_timestamp()
            """;

    /**
     * Insert a PENDING approval.
     * <p>
     * expires_at uses the database clock rather than the application clock.
     * <p>
     * Part 9 (V8): taint_labels and risk_flags are passed as sorted, comma-separated enum names.
     * string_to_array('', ',') is the empty array '{}', never NULL; non-empty values become a
     * one-dimensional array starting at index 1, as the V8 guard requires.
     */
    private static final String INSERT_PENDING = """
            INSERT INTO approvals (
                id,
                run_id,
                user_id,
                repo_id,
                action_type,
                title,
                pr_number,
                body,
                payload_sha256,
                status,
                expires_at,
                taint_labels,
                risk_flags
            )
            VALUES (
                ?, ?, ?, ?, ?, ?, ?, ?, ?,
                'PENDING',
                clock_timestamp() + make_interval(secs => ?),
                string_to_array(?, ','),
                string_to_array(?, ',')
            )
            """;

    // ------------------------------------------------------------------
    // Human decisions
    // ------------------------------------------------------------------

    /**
     * PENDING -> APPROVED or REJECTED.
     * <p>
     * The V7 trigger additionally enforces the decision ownership and
     * immutable-payload rules.
     */
    private static final String DECIDE = """
            UPDATE approvals
            SET status = ?,
                decided_by = ?,
                decided_at = clock_timestamp()
            WHERE id = ?
              AND user_id = ?
              AND status = 'PENDING'
              AND expires_at > clock_timestamp()
            """;

    /**
     * Conditional agent-run state transition.
     */
    private static final String TRANSITION_RUN = """
            UPDATE agent_runs
            SET status = ?,
                error_code = ?,
                finished_at = clock_timestamp()
            WHERE id = ?
              AND status = ?
            """;

    // ------------------------------------------------------------------
    // Expiry sweep
    // ------------------------------------------------------------------

    /**
     * Expires due PENDING approvals and cancels their WAITING_APPROVAL
     * runs in one database statement.
     *
     * <p>Both rows are locked with SKIP LOCKED. A concurrent decision
     * holding either row leaves the approval for the next sweep.
     *
     * <p>The data-modifying CTE updates the run; the main statement
     * updates the approval. They are part of the same SQL statement
     * and therefore commit or roll back together.
     */
    private static final String EXPIRE_DUE = """
            WITH due AS (
                SELECT
                    a.id,
                    a.run_id,
                    a.user_id
                FROM approvals a
                JOIN agent_runs r
                  ON r.id = a.run_id
                WHERE a.status = 'PENDING'
                  AND a.expires_at <= clock_timestamp()
                ORDER BY a.expires_at, a.id
                LIMIT ?
                FOR UPDATE OF r, a SKIP LOCKED
            ),
            cancelled AS (
                UPDATE agent_runs r
                SET status = 'CANCELLED',
                    error_code = 'APPROVAL_EXPIRED',
                    finished_at = clock_timestamp()
                FROM due
                WHERE r.id = due.run_id
                  AND r.status = 'WAITING_APPROVAL'
                RETURNING r.id
            )
            UPDATE approvals a
            SET status = 'EXPIRED',
                decided_at = clock_timestamp()
            FROM due
            WHERE a.id = due.id
            RETURNING
                a.id,
                a.run_id,
                a.user_id
            """;

    // ------------------------------------------------------------------
    // Row mapping
    // ------------------------------------------------------------------

    private static final RowMapper<ApprovalRow> MAPPER = (rs, rowNum) ->
            new ApprovalRow(
                    rs.getObject("id", UUID.class),
                    rs.getObject("run_id", UUID.class),
                    rs.getLong("user_id"),
                    rs.getLong("repo_id"),
                    rs.getString("full_name"),
                    rs.getBoolean("is_private"),
                    ActionType.valueOf(rs.getString("action_type")),
                    rs.getString("title"),
                    rs.getObject("pr_number", Integer.class),
                    rs.getString("body"),
                    rs.getString("payload_sha256"),
                    ApprovalStatus.valueOf(rs.getString("status")),
                    rs.getObject("decided_by", Long.class),
                    instant(rs, "decided_at"),
                    instant(rs, "created_at"),
                    instant(rs, "expires_at"),
                    rs.getBoolean("expired"),
                    parseEnumArray(rs.getArray("taint_labels"), TaintLabel.class, "taint_labels"),
                    parseEnumArray(rs.getArray("risk_flags"), RiskFlag.class, "risk_flags")
            );

    private final JdbcTemplate jdbc;

    public ApprovalRepository(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    }

    // ------------------------------------------------------------------
    // Reads
    // ------------------------------------------------------------------

    /**
     * Finds an approval belonging to the specified user.
     */
    public Optional<ApprovalRow> find(UUID id, long userId) {

        Objects.requireNonNull(id, "id");
        requirePositive(userId, "userId");

        return jdbc.query(
                FIND,
                MAPPER,
                id,
                userId
        ).stream().findFirst();
    }

    /**
     * Finds an approval for outbox execution.
     * <p>
     * This method is intended only for the trusted OutboxWorker.
     */
    public Optional<ApprovalRow> findForExecution(UUID id) {

        Objects.requireNonNull(id, "id");

        return jdbc.query(
                FIND_FOR_EXECUTION,
                MAPPER,
                id
        ).stream().findFirst();
    }

    /**
     * Lists approvals for one user.
     * <p>
     * Status and run ID are optional filters.
     * The requested limit is restricted to 1..100.
     */
    public List<ApprovalRow> list(
            long userId,
            ApprovalStatus status,
            UUID runId,
            int limit
    ) {

        requirePositive(userId, "userId");

        String statusValue = status == null
                ? null
                : status.name();

        int safeLimit = Math.max(
                1,
                Math.min(limit, MAX_LIST_LIMIT)
        );

        return jdbc.query(
                LIST,
                MAPPER,
                userId,
                statusValue,
                statusValue,
                runId,
                runId,
                safeLimit
        );
    }

    // ------------------------------------------------------------------
    // Writes: caller-owned transaction
    // ------------------------------------------------------------------

    /**
     * Locks the ACTION run and returns its current status.
     * <p>
     * Empty means the run does not belong to this user or is not an
     * ACTION run.
     */
    public Optional<AgentRunStatus> lockRunStatus(
            UUID runId,
            long userId
    ) {

        Objects.requireNonNull(runId, "runId");
        requirePositive(userId, "userId");

        return jdbc.queryForList(
                        LOCK_RUN_STATUS,
                        String.class,
                        runId,
                        userId
                )
                .stream()
                .findFirst()
                .map(AgentRunStatus::valueOf);
    }

    /**
     * Locks the approval row for a decision.
     * <p>
     * Caller must lock agent_runs first to preserve lock order.
     */
    public Optional<ApprovalRow> lockForDecision(
            UUID id,
            long userId
    ) {

        Objects.requireNonNull(id, "id");
        requirePositive(userId, "userId");

        return jdbc.query(
                LOCK_FOR_DECISION,
                MAPPER,
                id,
                userId
        ).stream().findFirst();
    }

    /**
     * Moves an ACTION run from RUNNING to WAITING_APPROVAL.
     * <p>
     * Returns false when the worker no longer owns the run or its
     * lease has expired.
     */
    public boolean openRun(
            UUID runId,
            String workerId,
            Integer totalTokens
    ) {

        Objects.requireNonNull(runId, "runId");
        requireWorkerId(workerId);

        if (totalTokens != null && totalTokens < 0) {
            throw new IllegalArgumentException(
                    "totalTokens must not be negative"
            );
        }

        return jdbc.update(
                OPEN_RUN,
                totalTokens,
                runId,
                workerId
        ) == 1;
    }

    /**
     * Inserts the PENDING approval for an ACTION run, with its taint labels and risk flags (Part 9).
     * <p>
     * Must be called in the same transaction as openRun().
     */
    public void insertPending(
            UUID runId,
            long userId,
            long repoId,
            ActionDraft draft,
            Duration ttl,
            Set<TaintLabel> taint,
            Set<RiskFlag> riskFlags
    ) {

        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(draft, "draft");
        Objects.requireNonNull(ttl, "ttl");
        Objects.requireNonNull(taint, "taint");
        Objects.requireNonNull(riskFlags, "riskFlags");

        requirePositive(userId, "userId");
        requirePositive(repoId, "repoId");

        if (ttl.isZero()
                || ttl.isNegative()
                || ttl.compareTo(MAX_APPROVAL_TTL) > 0) {

            throw new IllegalArgumentException(
                    "ttl must be positive and no longer than 30 days"
            );
        }

        long ttlMillis = ttl.toMillis();

        if (ttlMillis < 1) {
            throw new IllegalArgumentException(
                    "ttl must be at least 1 millisecond"
            );
        }

        int rows = jdbc.update(
                INSERT_PENDING,
                draft.approvalId(),
                runId,
                userId,
                repoId,
                draft.type().name(),
                draft.title(),
                draft.prNumber(),
                draft.body(),
                draft.sha256(),
                ttlMillis / 1000.0,
                csv(taint),
                csv(riskFlags)
        );

        if (rows != 1) {
            throw new IllegalStateException(
                    "approval insert changed " + rows + " rows"
            );
        }
    }

    /**
     * Applies a human decision.
     * <p>
     * Only APPROVED and REJECTED are valid target statuses.
     * Returns false if the approval is no longer PENDING or is expired.
     */
    public boolean decide(
            UUID id,
            long userId,
            ApprovalStatus to
    ) {

        Objects.requireNonNull(id, "id");
        requirePositive(userId, "userId");

        if (to != ApprovalStatus.APPROVED
                && to != ApprovalStatus.REJECTED) {

            throw new IllegalArgumentException(
                    "decide() only approves or rejects"
            );
        }

        return jdbc.update(
                DECIDE,
                to.name(),
                userId,
                id,
                userId
        ) == 1;
    }

    /**
     * Performs a conditional agent-run status transition.
     * <p>
     * Returns false if the run is not currently in the expected state.
     */
    public boolean transitionRun(
            UUID runId,
            AgentRunStatus from,
            AgentRunStatus to,
            AgentErrorCode errorCode
    ) {

        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");

        return jdbc.update(
                TRANSITION_RUN,
                to.name(),
                errorCode == null ? null : errorCode.name(),
                runId,
                from.name()
        ) == 1;
    }

    /**
     * Expires due PENDING approvals and cancels their waiting runs.
     * <p>
     * The batch limit is restricted to 1..500.
     */
    public List<Expired> expireDue(int limit) {

        int safeLimit = Math.max(
                1,
                Math.min(limit, MAX_EXPIRY_BATCH)
        );

        return jdbc.query(
                EXPIRE_DUE,
                (rs, rowNum) -> new Expired(
                        rs.getObject("id", UUID.class),
                        rs.getObject("run_id", UUID.class),
                        rs.getLong("user_id")
                ),
                safeLimit
        );
    }

    // ------------------------------------------------------------------
    // Helpers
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
                || workerId.length() > 100
                || workerId.indexOf('\u0000') >= 0) {

            throw new IllegalArgumentException(
                    "workerId must contain 1..100 valid characters"
            );
        }
    }

    /**
     * Part 9: deterministic serialization: enum names, sorted, comma-separated; "" for an empty set.
     */
    static String csv(Set<? extends Enum<?>> values) {

        Objects.requireNonNull(values, "values");

        return values.stream()
                .map(v -> Objects.requireNonNull(v, "enum value").name())
                .sorted()
                .collect(Collectors.joining(","));
    }

    /**
     * Part 9: parses a text[] column. NULL is treated as empty (the V8 columns are NOT NULL); a NULL
     * element or an unknown value fails closed with IllegalStateException.
     */
    static <E extends Enum<E>> Set<E> parseEnumArray(
            java.sql.Array array,
            Class<E> type,
            String column
    ) throws SQLException {

        if (array == null) {
            return Set.of();
        }

        Object raw = array.getArray();

        if (!(raw instanceof Object[] values)) {
            throw new IllegalStateException(column + " is not a one-dimensional text array");
        }

        EnumSet<E> out = EnumSet.noneOf(type);

        for (Object value : values) {

            if (!(value instanceof String name)) {
                throw new IllegalStateException(column + " contains a non-text or NULL element");
            }

            try {
                out.add(Enum.valueOf(type, name));
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException(column + " contains an unknown value", e);
            }
        }

        return Collections.unmodifiableSet(out);
    }

    private static <E extends Enum<E>> Set<E> immutable(
            Set<E> values,
            Class<E> type,
            String field
    ) {

        Objects.requireNonNull(values, field);

        EnumSet<E> copy = EnumSet.noneOf(type);

        for (E value : values) {
            copy.add(Objects.requireNonNull(value, field + " element"));
        }

        return Collections.unmodifiableSet(copy);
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