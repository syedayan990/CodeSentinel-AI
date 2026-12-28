package in.CodeSentinel.CodeSentinel_AI.agent;

import in.CodeSentinel.CodeSentinel_AI.action.ActionDraft;
import in.CodeSentinel.CodeSentinel_AI.action.ActionErrorCode;
import in.CodeSentinel.CodeSentinel_AI.action.ActionType;
import in.CodeSentinel.CodeSentinel_AI.action.OutboxRepository;
import in.CodeSentinel.CodeSentinel_AI.action.OutboxRepository.Claimed;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Step 11 preflight B1: {@link OutboxRepository} lease tokens against the REAL V7 constraints and trigger.
 *
 * <p>Same opt-in and safety gates as {@link AgentRunRepositoryPostgresIT} (it lives in this package to reuse
 * {@link AgentRunsMigrationIT}'s package-private guards): a single loopback host, a {@code *_migration_test}
 * database that the server confirms, and an EMPTY database before Flyway runs V1–V7. Never codesentinel_db.
 *
 * <pre>
 * .\mvnw.cmd -o test "-Dtest=OutboxRepositoryPostgresIT" "-Dsurefire.failIfNoSpecifiedTests=false"
 *     "-Dcodesentinel.migration.test.url=jdbc:postgresql://localhost:55432/outbox_migration_test"
 *     "-Dcodesentinel.migration.test.user=..."
 * </pre>
 */
@EnabledIfSystemProperty(named = AgentRunsMigrationIT.URL_PROPERTY, matches = "(?s).*")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OutboxRepositoryPostgresIT {

    /** Same object kinds as AgentRunsMigrationIT's probe (that constant is private there). */
    private static final String NON_EMPTY_PROBE = """
            SELECT
              (SELECT count(*) FROM pg_namespace
                WHERE nspname NOT LIKE 'pg\\_%' AND nspname NOT IN ('information_schema', 'public'))   AS schemas,
              (SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname NOT LIKE 'pg\\_%' AND n.nspname <> 'information_schema')              AS relations,
              (SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                WHERE n.nspname NOT LIKE 'pg\\_%' AND n.nspname <> 'information_schema')              AS functions,
              (SELECT count(*) FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace
                WHERE n.nspname NOT LIKE 'pg\\_%' AND n.nspname <> 'information_schema')              AS types,
              (SELECT count(*) FROM pg_extension WHERE extname <> 'plpgsql')                          AS extensions
            """;

    private static final String TOKEN = "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$";
    private static final Duration LONG = Duration.ofMinutes(5);
    private static final Duration SHORT = Duration.ofMillis(400);
    private static final String URL = "https://github.com/o/r/issues/";

    private final AtomicLong ids = new AtomicLong(50_000);
    private JdbcTemplate jdbc;
    private OutboxRepository outbox;
    private MigrateResult migration;
    private long user;
    private long repo;
    private UUID source;

    @BeforeAll
    void verifyTargetMigrateAndWire() throws Exception {
        String url = System.getProperty(AgentRunsMigrationIT.URL_PROPERTY);
        AgentRunsMigrationIT.TestDatabase target = AgentRunsMigrationIT.validateUrl(url);    // before any connection
        String user = AgentRunsMigrationIT.requireUser(System.getProperty(AgentRunsMigrationIT.USER_PROPERTY));
        String password = System.getenv(AgentRunsMigrationIT.PASSWORD_ENV);
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url);
        dataSource.setConnectionProperties(AgentRunsMigrationIT.connectionProperties(user, password));
        try (Connection probe = dataSource.getConnection()) {
            try (Statement s = probe.createStatement(); ResultSet rs = s.executeQuery(
                    "SELECT current_database(), host(inet_server_addr()), inet_server_port()")) {
                rs.next();
                AgentRunsMigrationIT.verifyServer(target, rs.getString(1), rs.getString(2), (Integer) rs.getObject(3));
            }
            try (Statement s = probe.createStatement(); ResultSet rs = s.executeQuery(NON_EMPTY_PROBE)) {
                rs.next();
                for (String kind : new String[]{"schemas", "relations", "functions", "types", "extensions"}) {
                    if (rs.getLong(kind) != 0) {
                        throw new IllegalStateException("Refusing migration test target: database '"
                                + target.database() + "' is not empty (" + kind + ")");
                    }
                }
            }
        }
        migration = Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .cleanDisabled(true).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        outbox = new OutboxRepository(jdbc);

        long n = ids.incrementAndGet();
        this.user = jdbc.queryForObject("INSERT INTO users (github_id, login) VALUES (?, ?) RETURNING id", Long.class,
                n, "user" + n);
        this.repo = jdbc.queryForObject("""
                INSERT INTO repos (user_id, github_repo_id, full_name, default_branch, is_private, status)
                VALUES (?, ?, 'o/r', 'main', false, 'READY') RETURNING id""", Long.class, this.user, n);
        this.source = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps)"
                + " VALUES (?, ?, ?, 'review', 3, 'COMPLETED', 8)", source, this.user, repo);
    }

    /** Every claimable row left by an earlier test is finalized, so each test claims only its own rows. */
    @BeforeEach
    void drainClaimableRows() {
        for (List<Claimed> batch = outbox.claimDue(LONG, 100); !batch.isEmpty(); batch = outbox.claimDue(LONG, 100)) {
            for (Claimed c : batch) {
                assertThat(outbox.markFailed(c.id(), c.leaseToken(), ActionErrorCode.INTERNAL_ERROR)).isTrue();
            }
        }
    }

    /** An APPROVED CREATE_ISSUE approval (on its own WAITING_APPROVAL action run) with a PENDING outbox row. */
    private long approvedOutboxRow(int maxAttempts) {
        UUID run = UUID.randomUUID();
        UUID approval = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps, run_kind,"
                + " source_run_id) VALUES (?, ?, ?, 'act', 3, 'WAITING_APPROVAL', 2, 'ACTION', ?)", run, user, repo, source);
        ActionDraft d = ActionDraft.of(approval, ActionType.CREATE_ISSUE, "Title", null, "Body");
        jdbc.update("""
                INSERT INTO approvals (id, run_id, user_id, repo_id, action_type, title, pr_number, body, payload_sha256,
                                       status, expires_at)
                VALUES (?, ?, ?, ?, 'CREATE_ISSUE', ?, NULL, ?, ?, 'PENDING', clock_timestamp() + interval '1 hour')""",
                approval, run, user, repo, d.title(), d.body(), d.sha256());
        jdbc.update("UPDATE approvals SET status = 'APPROVED', decided_by = ?, decided_at = clock_timestamp() WHERE id = ?",
                user, approval);
        assertThat(outbox.insertForApproval(approval, maxAttempts)).isEqualTo(1);
        return jdbc.queryForObject("SELECT id FROM outbox WHERE approval_id = ?", Long.class, approval);
    }

    private Map<String, Object> row(long id) {
        return jdbc.queryForMap("SELECT status, attempts, worker_id, lease_expires_at, external_url, last_error_code"
                + " FROM outbox WHERE id = ?", id);
    }

    private static void sleepPast(Duration lease) throws InterruptedException {
        Thread.sleep(lease.toMillis() + 400);
    }

    @Test
    void v1ToV10Applied() {
        assertThat(migration.success).isTrue();
        assertThat(migration.migrationsExecuted)   // Phase O0: was 10 (V10 newest); V11-V13 came in Phases J and K
                .isEqualTo(MigrationFiles.count());
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).endsWith("_migration_test");
    }

    @Test
    void eachClaimedRowGetsItsOwnFreshLowerCaseUuidAndItIsTheStoredValue() {
        List<Long> rows = List.of(approvedOutboxRow(5), approvedOutboxRow(5), approvedOutboxRow(5));

        List<Claimed> claimed = outbox.claimDue(LONG, 10);   // ONE statement claims all three

        assertThat(claimed).extracting(Claimed::id).containsExactlyInAnyOrderElementsOf(rows);
        assertThat(new HashSet<>(claimed.stream().map(Claimed::leaseToken).toList())).hasSize(3);   // not one per batch
        for (Claimed c : claimed) {
            assertThat(c.leaseToken()).matches(TOKEN);
            assertThat(c.attempts()).isEqualTo(1);
            Map<String, Object> r = row(c.id());
            assertThat(r.get("worker_id")).isEqualTo(c.leaseToken());
            assertThat(r.get("status")).isEqualTo("IN_PROGRESS");
            assertThat(outbox.markDone(c.id(), c.leaseToken(), String.valueOf(c.id()), URL + c.id())).isTrue();
        }
    }

    @Test
    void aReclaimGetsANewTokenAndTheStaleTokenCanNoLongerChangeTheRow() throws Exception {
        long id = approvedOutboxRow(5);
        Claimed first = outbox.claimDue(SHORT, 1).get(0);
        sleepPast(SHORT);

        Claimed second = outbox.claimDue(LONG, 1).get(0);   // expired lease reclaimed

        assertThat(second.id()).isEqualTo(id);
        assertThat(second.leaseToken()).matches(TOKEN).isNotEqualTo(first.leaseToken());
        assertThat(second.attempts()).isEqualTo(2);
        assertThat(row(id).get("worker_id")).isEqualTo(second.leaseToken());

        // the stale holder can neither complete, retry nor fail the reclaimed row
        assertThat(outbox.markDone(id, first.leaseToken(), "1", URL + 1)).isFalse();
        assertThat(outbox.markRetry(id, first.leaseToken(), ActionErrorCode.GITHUB_UNAVAILABLE, Duration.ofSeconds(1))).isFalse();
        assertThat(outbox.markFailed(id, first.leaseToken(), ActionErrorCode.INTERNAL_ERROR)).isFalse();
        Map<String, Object> r = row(id);
        assertThat(r.get("status")).isEqualTo("IN_PROGRESS");
        assertThat(r.get("worker_id")).isEqualTo(second.leaseToken());
        assertThat(r.get("external_url")).isNull();

        // the current holder can
        assertThat(outbox.markDone(id, second.leaseToken(), "1", URL + 1)).isTrue();
        r = row(id);
        assertThat(r.get("status")).isEqualTo("DONE");
        assertThat(r.get("worker_id")).isNull();
        assertThat(r.get("lease_expires_at")).isNull();
        assertThat(r.get("external_url")).isEqualTo(URL + 1);
    }

    @Test
    void theCurrentTokenCanRetryAndThenTheNextClaimsTokenCanFail() throws Exception {
        long id = approvedOutboxRow(5);
        Claimed first = outbox.claimDue(LONG, 1).get(0);

        assertThat(outbox.markRetry(id, first.leaseToken(), ActionErrorCode.GITHUB_UNAVAILABLE, Duration.ofMillis(1))).isTrue();
        Map<String, Object> r = row(id);
        assertThat(r.get("status")).isEqualTo("PENDING");
        assertThat(r.get("worker_id")).isNull();
        assertThat(r.get("last_error_code")).isEqualTo("GITHUB_UNAVAILABLE");
        Thread.sleep(50);

        Claimed retry = outbox.claimDue(LONG, 1).get(0);
        assertThat(retry.id()).isEqualTo(id);
        assertThat(retry.attempts()).isEqualTo(2);
        assertThat(retry.leaseToken()).isNotEqualTo(first.leaseToken());
        assertThat(outbox.markFailed(id, first.leaseToken(), ActionErrorCode.GITHUB_NOT_FOUND)).isFalse();
        assertThat(outbox.markFailed(id, retry.leaseToken(), ActionErrorCode.GITHUB_NOT_FOUND)).isTrue();
        r = row(id);
        assertThat(r.get("status")).isEqualTo("FAILED");
        assertThat(r.get("worker_id")).isNull();
        assertThat(r.get("last_error_code")).isEqualTo("GITHUB_NOT_FOUND");
    }

    @Test
    void anExpiredLeaseCannotCompleteRetryOrFailEvenWithItsOwnToken() throws Exception {
        long id = approvedOutboxRow(5);
        Claimed c = outbox.claimDue(SHORT, 1).get(0);
        sleepPast(SHORT);

        assertThat(outbox.markDone(id, c.leaseToken(), "1", URL + 1)).isFalse();
        assertThat(outbox.markRetry(id, c.leaseToken(), ActionErrorCode.GITHUB_UNAVAILABLE, Duration.ofSeconds(1))).isFalse();
        assertThat(outbox.markFailed(id, c.leaseToken(), ActionErrorCode.INTERNAL_ERROR)).isFalse();
        Map<String, Object> r = row(id);
        assertThat(r.get("status")).isEqualTo("IN_PROGRESS");
        assertThat(r.get("worker_id")).isEqualTo(c.leaseToken());
        assertThat(r.get("attempts")).isEqualTo(1);
        // (the next test's drain reclaims it under a new token and finalizes it)
    }

    @Test
    void theRealV7TriggerRejectsTheOldProcessIdAndAReusedToken() throws Exception {
        long id = approvedOutboxRow(5);

        // the pre-fix behaviour: a stable non-UUID worker id as the lease token
        assertThatThrownBy(() -> jdbc.update("UPDATE outbox SET status = 'IN_PROGRESS', attempts = attempts + 1,"
                + " worker_id = 'outbox:host:1234:abcd1234', lease_expires_at = clock_timestamp() + interval '1 minute'"
                + " WHERE id = ?", id))
                .isInstanceOf(DataAccessException.class)
                .satisfies(e -> assertThat(sqlState(e)).isEqualTo("23514"));

        // re-leasing an expired lease with the SAME token is refused: every claim needs a new token
        Claimed c = outbox.claimDue(SHORT, 1).get(0);
        sleepPast(SHORT);
        assertThatThrownBy(() -> jdbc.update("UPDATE outbox SET attempts = attempts + 1,"
                + " lease_expires_at = clock_timestamp() + interval '1 minute' WHERE id = ? AND worker_id = ?",
                id, c.leaseToken()))
                .isInstanceOf(DataAccessException.class)
                .satisfies(e -> assertThat(sqlState(e)).isEqualTo("23514"));

        // the repository's reclaim satisfies the trigger
        Claimed reclaimed = outbox.claimDue(LONG, 1).get(0);
        assertThat(reclaimed.leaseToken()).isNotEqualTo(c.leaseToken());
        assertThat(outbox.markFailed(id, reclaimed.leaseToken(), ActionErrorCode.INTERNAL_ERROR)).isTrue();
    }

    private static String sqlState(Throwable e) {
        List<Throwable> chain = new ArrayList<>();
        for (Throwable t = e; t != null && !chain.contains(t); t = t.getCause()) {
            chain.add(t);
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
        }
        return null;
    }
}
