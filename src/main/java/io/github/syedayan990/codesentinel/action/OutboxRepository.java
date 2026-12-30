package io.github.syedayan990.codesentinel.action;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.net.URI;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * SQL repository for the V7 outbox.
 *
 * <p>No method opens its own transaction. OutboxWorker owns the
 * business transactions and calls this repository inside them.
 *
 * <p>Claiming uses FOR UPDATE SKIP LOCKED and a database-clock lease.
 * Every claim stores a fresh per-row lease token (a lower-case UUID) in
 * worker_id; every subsequent mutation is fenced by that exact token and an
 * unexpired lease, so an expired or superseded holder cannot overwrite a
 * newer claim's result.
 *
 * <p>Final-attempt recovery is handled separately: an expired
 * IN_PROGRESS row with attempts >= max_attempts cannot be reclaimed
 * because the V7 constraint forbids another attempt. It must instead
 * be finalized as FAILED.
 */
@Repository
public class OutboxRepository {

    private static final int MAX_BATCH_SIZE = 100;
    private static final int MAX_ATTEMPTS = 20;

    private static final Duration MAX_LEASE =
            Duration.ofDays(1);

    /**
     * One claimed row. {@code leaseToken} is the exact value stored in outbox.worker_id for THIS claim: a fresh
     * lower-case UUID that must be passed back to {@link #markDone}, {@link #markRetry} or {@link #markFailed}.
     * A later claim of the same row stores a different token, so a stale holder can no longer change it.
     */
    public record Claimed(
            long id,
            UUID approvalId,
            int attempts,
            int maxAttempts,
            Instant createdAt,
            String leaseToken
    ) {

        public Claimed {
            requireLeaseToken(leaseToken);
        }

        /** Never prints the lease token. */
        @Override
        public String toString() {
            return "Claimed[id=" + id + ", approvalId=" + approvalId + ", attempts=" + attempts
                    + ", maxAttempts=" + maxAttempts + "]";
        }
    }

    /** V7 chk_outbox_worker_id_token: canonical lower-case UUID. */
    static final Pattern LEASE_TOKEN =
            Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

    public record Exhausted(
            long id,
            UUID approvalId,
            int attempts,
            int maxAttempts,
            Instant createdAt
    ) {
    }

    public record OutboxView(
            String status,
            int attempts,
            String externalUrl,
            String lastErrorCode,
            Instant completedAt
    ) {
    }

    // ------------------------------------------------------------------
    // Insert
    // ------------------------------------------------------------------

    /**
     * Creates an outbox row only for an APPROVED approval.
     * <p>
     * IMPORTANT:
     * payload_sha256 is NOT NULL in V7 and is part of the composite
     * foreign key referencing approvals(id, payload_sha256).
     */
    private static final String INSERT = """
            INSERT INTO outbox (
                approval_id,
                payload_sha256,
                max_attempts
            )
            SELECT
                id,
                payload_sha256,
                ?
            FROM approvals
            WHERE id = ?
              AND status = 'APPROVED'
            ON CONFLICT (approval_id) DO NOTHING
            """;

    // ------------------------------------------------------------------
    // Claim
    // ------------------------------------------------------------------

    /**
     * Claims due rows or reclaims expired leases.
     * <p>
     * A row with attempts == max_attempts must NOT be reclaimed:
     * the V7 constraint prohibits attempts from exceeding max_attempts.
     * <p>
     * worker_id is the V7 lease token: gen_random_uuid() is volatile, so PostgreSQL evaluates it once PER ROW and
     * every claimed row (and every reclaim of the same row) gets its own fresh lower-case UUID. The stored value
     * is returned, so the caller fences later updates with exactly the token in the database.
     */
    private static final String CLAIM = """
            UPDATE outbox o
            SET status = 'IN_PROGRESS',
                attempts = o.attempts + 1,
                worker_id = gen_random_uuid()::text,
                lease_expires_at = clock_timestamp()
                    + make_interval(secs => ?)
            WHERE o.id IN (
                SELECT id
                FROM outbox
                WHERE (
                    status = 'PENDING'
                    AND next_attempt_at <= clock_timestamp()
                    AND attempts < max_attempts
                )
                OR (
                    status = 'IN_PROGRESS'
                    AND lease_expires_at <= clock_timestamp()
                    AND attempts < max_attempts
                )
                ORDER BY
                    CASE
                        WHEN status = 'PENDING' THEN next_attempt_at
                        ELSE lease_expires_at
                    END,
                    id
                LIMIT ?
                FOR UPDATE SKIP LOCKED
            )
            RETURNING
                o.id,
                o.approval_id,
                o.attempts,
                o.max_attempts,
                o.created_at,
                o.worker_id
            """;

    // ------------------------------------------------------------------
    // Owner-fenced mutations
    // ------------------------------------------------------------------

    /**
     * A worker may mutate an IN_PROGRESS row only while:
     * - it holds the row's CURRENT lease token (worker_id), i.e. the token of the latest claim;
     * - the lease has not expired.
     */
    private static final String OWNED = """
            WHERE id = ?
              AND worker_id = ?
              AND status = 'IN_PROGRESS'
              AND lease_expires_at > clock_timestamp()
            """;

    /**
     * IN_PROGRESS -> DONE.
     * <p>
     * worker_id and lease_expires_at must both be NULL outside
     * IN_PROGRESS, as required by V7.
     */
    private static final String DONE = """
            UPDATE outbox
            SET status = 'DONE',
                external_id = ?,
                external_url = ?,
                last_error_code = NULL,
                worker_id = NULL,
                lease_expires_at = NULL,
                completed_at = clock_timestamp()
            """ + OWNED;

    /**
     * IN_PROGRESS -> PENDING.
     * <p>
     * Used for retryable failures while the current worker still owns
     * a live lease.
     */
    private static final String RETRY = """
            UPDATE outbox
            SET status = 'PENDING',
                last_error_code = ?,
                worker_id = NULL,
                lease_expires_at = NULL,
                next_attempt_at = clock_timestamp()
                    + make_interval(secs => ?)
            """ + OWNED;

    /**
     * IN_PROGRESS -> FAILED.
     * <p>
     * Used for permanent failures or an exhausted live attempt.
     */
    private static final String FAILED = """
            UPDATE outbox
            SET status = 'FAILED',
                last_error_code = ?,
                worker_id = NULL,
                lease_expires_at = NULL,
                completed_at = clock_timestamp()
            """ + OWNED;

    // ------------------------------------------------------------------
    // Exhausted lease recovery
    // ------------------------------------------------------------------

    /**
     * An expired final attempt cannot be reclaimed because V7 requires
     * each claim to increment attempts and attempts cannot exceed
     * max_attempts.
     * <p>
     * This query finalizes such rows as FAILED without requiring a
     * live worker lease. V7 explicitly permits this transition only
     * when attempts >= max_attempts.
     * <p>
     * IMPORTANT:
     * Call this inside an OutboxWorker-owned transaction and, in the
     * same transaction, mark the associated agent run FAILED and
     * write the corresponding audit event.
     */
    private static final String FAIL_EXHAUSTED = """
            WITH due AS (
                SELECT id
                FROM outbox
                WHERE status = 'IN_PROGRESS'
                  AND lease_expires_at <= clock_timestamp()
                  AND attempts >= max_attempts
                ORDER BY lease_expires_at, id
                LIMIT ?
                FOR UPDATE SKIP LOCKED
            )
            UPDATE outbox o
            SET status = 'FAILED',
                last_error_code = 'MAX_ATTEMPTS',
                worker_id = NULL,
                lease_expires_at = NULL,
                completed_at = clock_timestamp()
            FROM due
            WHERE o.id = due.id
            RETURNING
                o.id,
                o.approval_id,
                o.attempts,
                o.max_attempts,
                o.created_at
            """;

    // ------------------------------------------------------------------
    // Reads
    // ------------------------------------------------------------------

    private static final String FIND_BY_APPROVAL = """
            SELECT
                status,
                attempts,
                external_url,
                last_error_code,
                completed_at
            FROM outbox
            WHERE approval_id = ?
            """;

    private final JdbcTemplate jdbc;

    public OutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    }

    // ------------------------------------------------------------------
    // Insert
    // ------------------------------------------------------------------

    /**
     * Returns:
     * 1 when a new row is inserted;
     * 0 when the approval is not APPROVED or its outbox row already exists.
     */
    public int insertForApproval(UUID approvalId, int maxAttempts) {

        Objects.requireNonNull(approvalId, "approvalId");

        if (maxAttempts < 1 || maxAttempts > MAX_ATTEMPTS) {
            throw new IllegalArgumentException(
                    "maxAttempts must be between 1 and " + MAX_ATTEMPTS
            );
        }

        return jdbc.update(
                INSERT,
                maxAttempts,
                approvalId
        );
    }

    // ------------------------------------------------------------------
    // Claim
    // ------------------------------------------------------------------

    /**
     * Claims due work or expired leases.
     * <p>
     * Every successful claim increments attempts exactly once and stores a fresh lease token per row, returned
     * in {@link Claimed#leaseToken()}. There is no caller-supplied worker id: a stable process id must never be
     * used as the lease token (V7 requires a new token for every claim).
     */
    public List<Claimed> claimDue(
            Duration lease,
            int limit
    ) {

        requireLease(lease);

        int safeLimit = safeLimit(limit);

        return jdbc.query(
                CLAIM,
                (rs, rowNum) -> new Claimed(
                        rs.getLong("id"),
                        rs.getObject("approval_id", UUID.class),
                        rs.getInt("attempts"),
                        rs.getInt("max_attempts"),
                        instant(rs, "created_at"),
                        rs.getString("worker_id")
                ),
                lease.toMillis() / 1000.0,
                safeLimit
        );
    }

    // ------------------------------------------------------------------
    // Complete
    // ------------------------------------------------------------------

    /**
     * Marks the row DONE only if {@code leaseToken} is the row's current, unexpired lease token.
     * <p>
     * Returns false if the lease was lost (expired, or the row was reclaimed under a new token).
     */
    public boolean markDone(
            long id,
            String leaseToken,
            String externalId,
            String externalUrl
    ) {

        requireId(id);
        requireLeaseToken(leaseToken);
        validateExternalId(externalId);
        validateExternalUrl(externalUrl);

        return jdbc.update(
                DONE,
                externalId,
                externalUrl,
                id,
                leaseToken
        ) == 1;
    }

    // ------------------------------------------------------------------
    // Retry
    // ------------------------------------------------------------------

    /**
     * Returns an owned row to PENDING for a later retry.
     * <p>
     * Returns false when the lease has expired or the row was reclaimed under a new token.
     */
    public boolean markRetry(
            long id,
            String leaseToken,
            ActionErrorCode code,
            Duration delay
    ) {

        requireId(id);
        requireLeaseToken(leaseToken);
        Objects.requireNonNull(code, "code");
        requirePositiveDuration(delay, "delay");

        return jdbc.update(
                RETRY,
                code.name(),
                delay.toMillis() / 1000.0,
                id,
                leaseToken
        ) == 1;
    }

    // ------------------------------------------------------------------
    // Fail
    // ------------------------------------------------------------------

    /**
     * Marks an owned row FAILED.
     * <p>
     * Returns false when the lease has expired or the row was reclaimed under a new token.
     */
    public boolean markFailed(
            long id,
            String leaseToken,
            ActionErrorCode code
    ) {

        requireId(id);
        requireLeaseToken(leaseToken);
        Objects.requireNonNull(code, "code");

        return jdbc.update(
                FAILED,
                code.name(),
                id,
                leaseToken
        ) == 1;
    }

    // ------------------------------------------------------------------
    // Final-attempt recovery
    // ------------------------------------------------------------------

    /**
     * Finalizes expired leases whose retry budget is exhausted.
     * <p>
     * This method changes the outbox rows to FAILED. The caller must
     * use the returned approval IDs to update the related agent runs
     * and append audit records in the SAME transaction.
     * <p>
     * Do not call this as an independent transaction if the run and
     * audit updates must remain atomic.
     */
    public List<Exhausted> failExpiredExhausted(int limit) {

        int safeLimit = safeLimit(limit);

        return jdbc.query(
                FAIL_EXHAUSTED,
                (rs, rowNum) -> new Exhausted(
                        rs.getLong("id"),
                        rs.getObject("approval_id", UUID.class),
                        rs.getInt("attempts"),
                        rs.getInt("max_attempts"),
                        instant(rs, "created_at")
                ),
                safeLimit
        );
    }

    // ------------------------------------------------------------------
    // Read status
    // ------------------------------------------------------------------

    public Optional<OutboxView> findByApproval(UUID approvalId) {

        Objects.requireNonNull(approvalId, "approvalId");

        return jdbc.query(
                FIND_BY_APPROVAL,
                (rs, rowNum) -> new OutboxView(
                        rs.getString("status"),
                        rs.getInt("attempts"),
                        rs.getString("external_url"),
                        rs.getString("last_error_code"),
                        instant(rs, "completed_at")
                ),
                approvalId
        ).stream().findFirst();
    }

    // ------------------------------------------------------------------
    // Validation helpers
    // ------------------------------------------------------------------

    private static int safeLimit(int limit) {
        return Math.max(1, Math.min(limit, MAX_BATCH_SIZE));
    }

    private static void requireId(long id) {
        if (id <= 0) {
            throw new IllegalArgumentException(
                    "outbox id must be positive"
            );
        }
    }

    /** The lease token must be a canonical lower-case UUID (V7 chk_outbox_worker_id_token). */
    static void requireLeaseToken(String leaseToken) {

        if (leaseToken == null || !LEASE_TOKEN.matcher(leaseToken).matches()) {

            throw new IllegalArgumentException(
                    "lease token must be a canonical lower-case UUID"
            );
        }
    }

    private static void requireLease(Duration lease) {

        requirePositiveDuration(lease, "lease");

        if (lease.toMillis() < 1
                || lease.compareTo(MAX_LEASE) > 0) {

            throw new IllegalArgumentException(
                    "lease must be between 1 millisecond and 1 day"
            );
        }
    }

    private static void requirePositiveDuration(
            Duration duration,
            String field
    ) {

        if (duration == null
                || duration.isZero()
                || duration.isNegative()) {

            throw new IllegalArgumentException(
                    field + " must be positive"
            );
        }

        if (duration.toMillis() < 1) {
            throw new IllegalArgumentException(
                    field + " must be at least 1 millisecond"
            );
        }
    }

    private static void validateExternalId(String externalId) {

        if (externalId == null
                || externalId.isBlank()
                || externalId.length() > 50
                || externalId.indexOf('\u0000') >= 0) {

            throw new IllegalArgumentException(
                    "externalId must contain 1..50 valid characters"
            );
        }
    }

    private static void validateExternalUrl(String externalUrl) {

        if (externalUrl == null
                || externalUrl.isBlank()
                || externalUrl.length() > 500
                || externalUrl.indexOf('\u0000') >= 0) {

            throw new IllegalArgumentException(
                    "externalUrl must contain 1..500 valid characters"
            );
        }

        try {

            URI uri = URI.create(externalUrl);

            if (!uri.isAbsolute()
                    || !"https".equalsIgnoreCase(uri.getScheme())
                    || uri.getHost() == null
                    || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null
                    || uri.getRawFragment() != null
                    || uri.getRawPath() == null
                    || !uri.getRawPath().startsWith("/")
                    || uri.getRawPath().length() < 2) {

                throw new IllegalArgumentException(
                        "externalUrl must be a valid HTTPS resource URL"
                );
            }

        } catch (IllegalArgumentException e) {

            throw new IllegalArgumentException(
                    "externalUrl must be a valid HTTPS resource URL"
            );
        }
    }

    private static Instant instant(
            java.sql.ResultSet rs,
            String column
    ) throws java.sql.SQLException {

        Timestamp timestamp = rs.getTimestamp(column);

        return timestamp == null
                ? null
                : timestamp.toInstant();
    }
}