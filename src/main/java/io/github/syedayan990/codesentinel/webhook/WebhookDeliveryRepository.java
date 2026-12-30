package io.github.syedayan990.codesentinel.webhook;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * webhook_deliveries (V10):
 * Deduplication by X-GitHub-Delivery and deferred push management.
 */
@Repository
public class WebhookDeliveryRepository {

    public enum Status {
        RECEIVED,
        QUEUED,
        DEFERRED,
        IGNORED,
        FAILED
    }

    /**
     * Claims a new delivery or reclaims one that previously FAILED.
     * <p>
     * Any other existing status is treated as a duplicate.
     * <p>
     * Attempts increments only when an existing FAILED delivery
     * is reclaimed.
     */
    private static final String CLAIM = """
            INSERT INTO webhook_deliveries (
                delivery_id,
                event,
                github_repo_id,
                repo_full_name,
                ref,
                after_sha,
                status
            )
            VALUES (?, ?, ?, ?, ?, ?, 'RECEIVED')

            ON CONFLICT (delivery_id) DO UPDATE
            SET
                event = EXCLUDED.event,
                github_repo_id = EXCLUDED.github_repo_id,
                repo_full_name = EXCLUDED.repo_full_name,
                ref = EXCLUDED.ref,
                after_sha = EXCLUDED.after_sha,
                status = 'RECEIVED',
                attempts = webhook_deliveries.attempts + 1,
                received_at = now(),
                result = NULL,
                job_ids = ARRAY[]::bigint[],
                pending_repo_ids = ARRAY[]::bigint[],
                processed_at = NULL

            WHERE webhook_deliveries.status = 'FAILED'

            RETURNING attempts
            """;

    private static final String FINISH = """
            UPDATE webhook_deliveries
            SET
                status = ?,
                result = ?,
                job_ids = ?,
                pending_repo_ids = ?,
                processed_at = now()
            WHERE delivery_id = ?
            """;

    private static final String FIND_DEFERRED = """
            SELECT delivery_id, pending_repo_ids
            FROM webhook_deliveries
            WHERE status = 'DEFERRED'
            ORDER BY received_at
            LIMIT ?
            """;

    /**
     * Resolves one deferred delivery.
     * <p>
     * If repositories are still waiting, status remains DEFERRED.
     * If jobs were created, status becomes QUEUED.
     * If neither remains, status becomes IGNORED.
     */
    private static final String RESOLVE_DEFERRED = """
            WITH next_state AS (
                SELECT
                    ?::bigint[] AS pending_repo_ids,
                    ?::bigint[] AS new_job_ids
            )
            UPDATE webhook_deliveries d
            SET
                pending_repo_ids = n.pending_repo_ids,
                job_ids = d.job_ids || n.new_job_ids,

                status = CASE
                    WHEN cardinality(n.pending_repo_ids) > 0
                        THEN 'DEFERRED'
                    WHEN cardinality(n.new_job_ids) > 0
                        THEN 'QUEUED'
                    ELSE 'IGNORED'
                END,

                result = CASE
                    WHEN cardinality(n.pending_repo_ids) > 0
                        THEN 'index job active'
                    WHEN cardinality(n.new_job_ids) > 0
                        THEN 'incremental re-index'
                    ELSE 'no connected indexed repositories remain'
                END,

                processed_at = now()

            FROM next_state n

            WHERE d.delivery_id = ?
              AND d.status = 'DEFERRED'
            """;

    private static final String PURGE = """
            DELETE FROM webhook_deliveries
            WHERE received_at < now() - make_interval(secs => ?)
            """;

    public record Deferred(
            String deliveryId,
            List<Long> pendingRepoIds
    ) {

        public Deferred {
            pendingRepoIds = pendingRepoIds == null
                    ? List.of()
                    : List.copyOf(pendingRepoIds);
        }
    }

    private final JdbcTemplate jdbc;

    public WebhookDeliveryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * True when this delivery should be processed now.
     * False when this delivery is already claimed or processed.
     */
    public boolean claim(
            String deliveryId,
            String event,
            Long githubRepoId,
            String repoFullName,
            String ref,
            String afterSha
    ) {

        if (deliveryId == null || deliveryId.isBlank()) {
            throw new IllegalArgumentException(
                    "Webhook delivery ID must not be blank"
            );
        }

        if (event == null || event.isBlank()) {
            throw new IllegalArgumentException(
                    "Webhook event must not be blank"
            );
        }

        return !jdbc.queryForList(
                CLAIM,
                Integer.class,
                deliveryId,
                event,
                githubRepoId,
                cut(repoFullName, 200),
                cut(ref, 255),
                cut(afterSha, 40)
        ).isEmpty();
    }

    /**
     * Marks a claimed delivery with its final processing state.
     */
    public void finish(
            String deliveryId,
            Status status,
            String result,
            List<Long> jobIds,
            List<Long> pendingRepoIds
    ) {

        if (deliveryId == null || deliveryId.isBlank()) {
            throw new IllegalArgumentException(
                    "Webhook delivery ID must not be blank"
            );
        }

        if (status == null || status == Status.RECEIVED) {
            throw new IllegalArgumentException(
                    "A final webhook status is required"
            );
        }

        int updated = jdbc.update(FINISH, ps -> {

            ps.setString(1, status.name());
            ps.setString(2, cut(result, 100));

            ps.setArray(
                    3,
                    longs(ps.getConnection(), jobIds)
            );

            ps.setArray(
                    4,
                    longs(ps.getConnection(), pendingRepoIds)
            );

            ps.setString(5, deliveryId);
        });

        if (updated != 1) {
            throw new IllegalStateException(
                    "Could not finish webhook delivery"
            );
        }
    }

    /**
     * Returns the oldest deferred deliveries.
     */
    public List<Deferred> findDeferred(int limit) {

        if (limit < 1) {
            throw new IllegalArgumentException(
                    "Deferred delivery limit must be positive"
            );
        }

        return jdbc.query(FIND_DEFERRED, (rs, rowNum) -> {

            Array array = rs.getArray("pending_repo_ids");

            List<Long> ids = new ArrayList<>();

            if (array != null) {
                try {

                    Object[] values = (Object[]) array.getArray();

                    for (Object value : values) {
                        if (value instanceof Number number) {
                            ids.add(number.longValue());
                        }
                    }

                } finally {
                    array.free();
                }
            }

            return new Deferred(
                    rs.getString("delivery_id"),
                    ids
            );

        }, limit);
    }

    /**
     * Updates a deferred delivery after attempting to queue its repositories.
     */
    public void resolveDeferred(
            String deliveryId,
            List<Long> stillPending,
            List<Long> newJobIds
    ) {

        if (deliveryId == null || deliveryId.isBlank()) {
            throw new IllegalArgumentException(
                    "Webhook delivery ID must not be blank"
            );
        }

        jdbc.update(RESOLVE_DEFERRED, ps -> {

            ps.setArray(
                    1,
                    longs(ps.getConnection(), stillPending)
            );

            ps.setArray(
                    2,
                    longs(ps.getConnection(), newJobIds)
            );

            ps.setString(3, deliveryId);
        });
    }

    /**
     * Removes webhook delivery records older than the configured retention.
     */
    public int purgeOlderThan(Duration age) {

        Objects.requireNonNull(
                age,
                "Retention age must not be null"
        );

        if (age.isNegative() || age.isZero() || age.toSeconds() < 1) {
            throw new IllegalArgumentException(
                    "Retention age must be at least one second"
            );
        }

        return jdbc.update(
                PURGE,
                (double) age.toSeconds()
        );
    }

    /**
     * Converts Java Long IDs into PostgreSQL BIGINT[].
     */
    private static Array longs(
            java.sql.Connection connection,
            List<Long> values
    ) throws java.sql.SQLException {

        Long[] ids = values == null
                ? new Long[0]
                : values.stream()
                .filter(Objects::nonNull)
                .distinct()
                .toArray(Long[]::new);

        return connection.createArrayOf(
                "bigint",
                ids
        );
    }

    /**
     * Truncates persisted metadata to the database column limit.
     */
    static String cut(String value, int max) {

        return value == null || value.length() <= max
                ? value
                : value.substring(0, max);
    }
}