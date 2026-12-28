package in.CodeSentinel.CodeSentinel_AI.api;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * Phase L1: read-only aggregates of ONE user's own activity for {@code GET /api/me/observability}. Every query is
 * filtered by {@code user_id = ?} and a bounded {@code created_at >= ?} on the existing per-user indexes
 * ({@code idx_index_jobs_user_id}, {@code idx_agent_runs_user_created}, {@code idx_approvals_user_created}); none reads
 * {@code code_chunks}, a goal, a prompt, a body or any other text. Days are UTC calendar days.
 */
@Repository
public class ObservabilityQueries {

    /** Counts by status and kind; {@code tokens} is a sum. */
    public record StatusCount(String status, String kind, long count, long tokens) {
    }

    public record IndexTotals(long jobs, long done, long failed, long active, long chunksReused, long chunksEmbedded,
                              long embeddingTokens, long skippedFiles, long skippedBinary) {
    }

    public record IndexDay(LocalDate day, long jobs, long chunksReused, long chunksEmbedded, long embeddingTokens) {
    }

    public record RunDay(LocalDate day, long runs, long tokens) {
    }

    static final String REPOS = """
            SELECT status, count(*) AS n FROM repos
            WHERE user_id = ? AND status <> 'DISCONNECTED'
            GROUP BY status""";

    static final String INDEX_TOTALS = """
            SELECT count(*) AS jobs,
                   count(*) FILTER (WHERE status = 'DONE') AS done,
                   count(*) FILTER (WHERE status = 'FAILED') AS failed,
                   count(*) FILTER (WHERE status IN ('QUEUED', 'RUNNING')) AS active,
                   coalesce(sum(chunks_reused), 0) AS reused,
                   coalesce(sum(chunks_embedded), 0) AS embedded,
                   coalesce(sum(embedding_tokens), 0) AS tokens,
                   coalesce(sum(skipped_files), 0) AS skipped,
                   coalesce(sum(skipped_binary), 0) AS binary
            FROM index_jobs
            WHERE user_id = ? AND created_at >= ?""";

    static final String INDEX_DAYS = """
            SELECT (created_at AT TIME ZONE 'UTC')::date AS day, count(*) AS jobs,
                   coalesce(sum(chunks_reused), 0) AS reused,
                   coalesce(sum(chunks_embedded), 0) AS embedded,
                   coalesce(sum(embedding_tokens), 0) AS tokens
            FROM index_jobs
            WHERE user_id = ? AND created_at >= ?
            GROUP BY 1 ORDER BY 1""";

    static final String RUNS = """
            SELECT status, run_kind, count(*) AS n, coalesce(sum(total_tokens), 0) AS tokens
            FROM agent_runs
            WHERE user_id = ? AND created_at >= ?
            GROUP BY status, run_kind""";

    static final String RUN_DAYS = """
            SELECT (created_at AT TIME ZONE 'UTC')::date AS day, count(*) AS runs,
                   coalesce(sum(total_tokens), 0) AS tokens
            FROM agent_runs
            WHERE user_id = ? AND created_at >= ?
            GROUP BY 1 ORDER BY 1""";

    static final String APPROVALS = """
            SELECT status, count(*) AS n FROM approvals
            WHERE user_id = ? AND created_at >= ?
            GROUP BY status""";

    static final String EXECUTIONS = """
            SELECT o.status, count(*) AS n
            FROM outbox o
            JOIN approvals a ON a.id = o.approval_id
            WHERE a.user_id = ? AND a.created_at >= ?
            GROUP BY o.status""";

    private final JdbcTemplate jdbc;

    public ObservabilityQueries(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<StatusCount> repos(long userId) {
        return jdbc.query(REPOS, (rs, i) -> new StatusCount(rs.getString("status"), null, rs.getLong("n"), 0), userId);
    }

    public IndexTotals indexTotals(long userId, Instant from) {
        return jdbc.queryForObject(INDEX_TOTALS, (rs, i) -> new IndexTotals(rs.getLong("jobs"), rs.getLong("done"),
                rs.getLong("failed"), rs.getLong("active"), rs.getLong("reused"), rs.getLong("embedded"),
                rs.getLong("tokens"), rs.getLong("skipped"), rs.getLong("binary")), userId, Timestamp.from(from));
    }

    public List<IndexDay> indexDays(long userId, Instant from) {
        return jdbc.query(INDEX_DAYS, (rs, i) -> new IndexDay(rs.getObject("day", LocalDate.class), rs.getLong("jobs"),
                rs.getLong("reused"), rs.getLong("embedded"), rs.getLong("tokens")), userId, Timestamp.from(from));
    }

    public List<StatusCount> runs(long userId, Instant from) {
        return jdbc.query(RUNS, (rs, i) -> new StatusCount(rs.getString("status"), rs.getString("run_kind"),
                rs.getLong("n"), rs.getLong("tokens")), userId, Timestamp.from(from));
    }

    public List<RunDay> runDays(long userId, Instant from) {
        return jdbc.query(RUN_DAYS, (rs, i) -> new RunDay(rs.getObject("day", LocalDate.class), rs.getLong("runs"),
                rs.getLong("tokens")), userId, Timestamp.from(from));
    }

    public List<StatusCount> approvals(long userId, Instant from) {
        return jdbc.query(APPROVALS, (rs, i) -> new StatusCount(rs.getString("status"), null, rs.getLong("n"), 0),
                userId, Timestamp.from(from));
    }

    public List<StatusCount> executions(long userId, Instant from) {
        return jdbc.query(EXECUTIONS, (rs, i) -> new StatusCount(rs.getString("status"), null, rs.getLong("n"), 0),
                userId, Timestamp.from(from));
    }
}
