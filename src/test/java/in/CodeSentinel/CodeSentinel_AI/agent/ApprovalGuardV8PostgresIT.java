package in.CodeSentinel.CodeSentinel_AI.agent;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.postgresql.util.PSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Part 9 Step 2: V8 (taint labels, risk flags and the rewritten approval guard) against a REAL PostgreSQL.
 *
 * <p>Proves that V8 keeps every V7 approval-guard rule and SQLSTATE (INSERT, UPDATE, DELETE, expiry,
 * decisions, the ACTION-run foreign key and the outbox protections), adds immutability of
 * {@code taint_labels} / {@code risk_flags}, and accepts only canonical label arrays: empty, or
 * one-dimensional with lower bound 1, without NULL elements or duplicates.
 *
 * <p>Same opt-in and safety gates as {@link OutboxRepositoryPostgresIT} (it reuses
 * {@link AgentRunsMigrationIT}'s guards): a single loopback host, a {@code *_migration_test} database that the
 * server confirms, and an EMPTY database before Flyway runs V1–V8. Never codesentinel_db.
 *
 * <pre>
 * .\mvnw.cmd -o test "-Dtest=ApprovalGuardV8PostgresIT" "-Dsurefire.failIfNoSpecifiedTests=false"
 *     "-Dcodesentinel.migration.test.url=jdbc:postgresql://localhost:55432/approvals_migration_test"
 *     "-Dcodesentinel.migration.test.user=..."
 * </pre>
 */
@EnabledIfSystemProperty(named = AgentRunsMigrationIT.URL_PROPERTY, matches = "(?s).*")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApprovalGuardV8PostgresIT {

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

    /** The statement Part 9 uses to add taint labels to a run (set union, sorted). */
    private static final String RECORD_TAINT = """
            UPDATE agent_runs
            SET taint_labels = ARRAY(SELECT DISTINCT l FROM unnest(taint_labels || string_to_array(?, ',')) AS l ORDER BY l)
            WHERE id = ? AND worker_id = ? AND status = 'RUNNING' AND lease_expires_at > clock_timestamp()
            """;

    private static final String CHECK = "23514";
    private static final String FOREIGN_KEY = "23503";
    private static final String NOT_NULL = "23502";
    private static final String PRIVILEGE = "42501";
    private static final String GENERATED = "428C9";
    private static final String HASH = "a".repeat(64);

    private final AtomicLong ids = new AtomicLong(80_000);
    private JdbcTemplate jdbc;
    private MigrateResult migration;
    private long alice;
    private long bob;
    private long repoA;
    private long repoB;
    private long repoC;
    private UUID sourceA;
    private UUID sourceB;
    private UUID sourceC;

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

        alice = user();
        bob = user();
        repoA = repo(alice);
        repoB = repo(alice);
        repoC = repo(bob);
        sourceA = completedReview(alice, repoA);
        sourceB = completedReview(alice, repoB);
        sourceC = completedReview(bob, repoC);
    }

    // ------------------------------------------------------------------ fixtures

    private long user() {
        long n = ids.incrementAndGet();
        return jdbc.queryForObject("INSERT INTO users (github_id, login) VALUES (?, ?) RETURNING id", Long.class,
                n, "v8user" + n);
    }

    private long repo(long owner) {
        long n = ids.incrementAndGet();
        return jdbc.queryForObject("""
                INSERT INTO repos (user_id, github_repo_id, full_name, default_branch, is_private, status)
                VALUES (?, ?, ?, 'main', false, 'READY') RETURNING id""", Long.class, owner, n, "o/r" + n);
    }

    private UUID completedReview(long owner, long repoId) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps)"
                + " VALUES (?, ?, ?, 'review', 3, 'COMPLETED', 8)", id, owner, repoId);
        return id;
    }

    /** A REVIEW run; a RUNNING one has worker 'w1' and a live lease (V6). */
    private UUID reviewRun(long owner, long repoId, String status) {
        UUID id = UUID.randomUUID();
        boolean running = "RUNNING".equals(status);
        jdbc.update("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps, worker_id,"
                        + " lease_expires_at) VALUES (?, ?, ?, 'rev', 3, ?, 8, ?, "
                        + (running ? "clock_timestamp() + interval '5 minutes'" : "NULL") + ")",
                id, owner, repoId, status, running ? "w1" : null);
        return id;
    }

    /** An ACTION run based on {@code source} (same owner and repository as the source). */
    private UUID actionRun(UUID source, String status) {
        UUID id = UUID.randomUUID();
        boolean running = "RUNNING".equals(status);
        jdbc.update("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps, run_kind,"
                        + " source_run_id, worker_id, lease_expires_at)"
                        + " SELECT ?, user_id, repo_id, 'act', 3, ?, 2, 'ACTION', id, ?, "
                        + (running ? "clock_timestamp() + interval '5 minutes'" : "NULL")
                        + " FROM agent_runs WHERE id = ?",
                id, status, running ? "w1" : null, source);
        return id;
    }

    /** Part 8-style INSERT: the V8 columns are not named, so the database defaults apply. */
    private UUID insertPart8(UUID run, long owner, long repoId) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO approvals (id, run_id, user_id, repo_id, action_type, title, pr_number, body, payload_sha256,
                                       status, expires_at)
                VALUES (?, ?, ?, ?, 'CREATE_ISSUE', 'Title', NULL, 'Body', ?, 'PENDING',
                        clock_timestamp() + make_interval(secs => 3600))""", id, run, owner, repoId, HASH);
        return id;
    }

    /**
     * INSERT naming the V8 columns. {@code taint} and {@code flags} are SQL expressions written by these tests
     * (array literals, NULL, ARRAY[]), never external input.
     */
    private UUID insertWith(String taint, String flags, String expires) {
        UUID run = actionRun(sourceA, "RUNNING");
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO approvals (id, run_id, user_id, repo_id, action_type, title, pr_number, body,"
                        + " payload_sha256, status, expires_at, taint_labels, risk_flags)"
                        + " VALUES (?, ?, ?, ?, 'CREATE_ISSUE', 'Title', NULL, 'Body', ?, 'PENDING', "
                        + expires + ", " + taint + ", " + flags + ")",
                id, run, alice, repoA, HASH);
        return id;
    }

    private UUID insertWith(String taint, String flags) {
        return insertWith(taint, flags, "clock_timestamp() + interval '1 hour'");
    }

    private UUID tainted() {
        return insertWith("'{INJECTION_SUSPECTED,UNTRUSTED_REPO_CONTENT}'", "'{MENTION}'");
    }

    private void approve(UUID approval) {
        assertThat(jdbc.update("UPDATE approvals SET status = 'APPROVED', decided_by = user_id,"
                + " decided_at = clock_timestamp() WHERE id = ?", approval)).isEqualTo(1);
    }

    private String arrays(UUID approval) {
        return jdbc.queryForObject("SELECT taint_labels::text || '|' || risk_flags::text FROM approvals WHERE id = ?",
                String.class, approval);
    }

    private String runTaint(UUID run) {
        return jdbc.queryForObject("SELECT taint_labels::text FROM agent_runs WHERE id = ?", String.class, run);
    }

    private long outboxRow(UUID approvedApproval) {
        jdbc.update("INSERT INTO outbox (approval_id, payload_sha256, max_attempts) VALUES (?, ?, 5)",
                approvedApproval, HASH);
        return jdbc.queryForObject("SELECT id FROM outbox WHERE approval_id = ?", Long.class, approvedApproval);
    }

    private interface Sql {
        void run() throws Exception;
    }

    /** The statement fails with {@code sqlState} (and, when given, names {@code constraint}). */
    private static void rejects(String sqlState, String constraint, String messagePart, Sql sql) {
        assertThatThrownBy(sql::run)
                .satisfies(e -> assertThat(sqlState(e)).as("SQLSTATE").isEqualTo(sqlState))
                .satisfies(e -> {
                    if (constraint != null) {
                        assertThat(constraint(e)).as("constraint").isEqualTo(constraint);
                    }
                })
                .satisfies(e -> {
                    if (messagePart != null) {
                        assertThat(serverMessage(e)).as("message").contains(messagePart);
                    }
                });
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

    private static PSQLException psql(Throwable e) {
        List<Throwable> chain = new ArrayList<>();
        for (Throwable t = e; t != null && !chain.contains(t); t = t.getCause()) {
            chain.add(t);
            if (t instanceof PSQLException p) {
                return p;
            }
        }
        return null;
    }

    private static String constraint(Throwable e) {
        PSQLException p = psql(e);
        return p == null || p.getServerErrorMessage() == null ? null : p.getServerErrorMessage().getConstraint();
    }

    private static String serverMessage(Throwable e) {
        PSQLException p = psql(e);
        return p == null || p.getServerErrorMessage() == null ? String.valueOf(e.getMessage())
                : p.getServerErrorMessage().getMessage();
    }

    // ------------------------------------------------------------------ A. migration and catalog

    @Test
    void v1ToV10AppliedToTheDisposableDatabase() {
        assertThat(migration.success).isTrue();
        assertThat(migration.migrationsExecuted)   // Phase O0: was 10 (V10 newest); V11-V13 came in Phases J and K
                .isEqualTo(MigrationFiles.count());
        assertThat(migration.targetSchemaVersion).isEqualTo(MigrationFiles.latestVersion());
        assertThat(jdbc.queryForList("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank",
                String.class)).containsExactlyElementsOf(MigrationFiles.versions().stream().map(String::valueOf).toList());   // Phase O0: was "1".."10"; V11-V13 came in Phases J and K
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).endsWith("_migration_test");
    }

    @Test
    void theV7TriggersStillGuardApprovalsAndOutbox() {
        assertThat(jdbc.queryForList("SELECT tgname FROM pg_trigger WHERE tgrelid = 'approvals'::regclass"
                + " AND NOT tgisinternal ORDER BY 1", String.class))
                .containsExactly("trg_approvals_guard", "trg_approvals_no_truncate");
        assertThat(jdbc.queryForObject("SELECT pg_get_triggerdef(oid) FROM pg_trigger WHERE tgname = 'trg_approvals_guard'",
                String.class)).contains("BEFORE INSERT OR DELETE OR UPDATE ON public.approvals")
                .contains("FOR EACH ROW EXECUTE FUNCTION codesentinel_approvals_guard()");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_trigger WHERE tgfoid = 'codesentinel_approvals_guard'::regproc",
                Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT tgname FROM pg_trigger WHERE tgrelid = 'outbox'::regclass"
                + " AND NOT tgisinternal ORDER BY 1", String.class))
                .containsExactly("trg_outbox_guard", "trg_outbox_insert_guard", "trg_outbox_no_truncate");
    }

    @Test
    void theV8ColumnsAndConstraintsExist() {
        assertThat(jdbc.queryForList("""
                SELECT table_name || '.' || column_name || ':' || data_type || ':' || is_nullable || ':' || column_default
                FROM information_schema.columns
                WHERE table_schema = 'public' AND column_name IN ('taint_labels', 'risk_flags') ORDER BY 1""", String.class))
                .containsExactly(
                        "agent_runs.taint_labels:ARRAY:NO:'{}'::text[]",
                        "approvals.risk_flags:ARRAY:NO:'{}'::text[]",
                        "approvals.taint_labels:ARRAY:NO:'{}'::text[]");
        assertThat(jdbc.queryForList("SELECT conname FROM pg_constraint WHERE conname IN ('chk_agent_runs_taint_labels',"
                + " 'chk_agent_runs_taint_labels_shape', 'chk_approvals_taint_labels', 'chk_approvals_risk_flags')"
                + " ORDER BY 1", String.class))
                .containsExactly("chk_agent_runs_taint_labels", "chk_agent_runs_taint_labels_shape",
                        "chk_approvals_risk_flags", "chk_approvals_taint_labels");
    }

    // ------------------------------------------------------------------ B. agent_runs.taint_labels

    @Test
    void aNewRunStoresTheEmptyDefault() {
        UUID review = reviewRun(alice, repoA, "COMPLETED");
        UUID action = actionRun(sourceA, "RUNNING");
        assertThat(runTaint(review)).isEqualTo("{}");
        assertThat(runTaint(action)).isEqualTo("{}");
        assertThat(jdbc.queryForObject("SELECT bool_and(cardinality(taint_labels) = 0) FROM agent_runs WHERE id IN (?, ?)",
                Boolean.class, review, action)).isTrue();
    }

    @Test
    void thePart9RecordTaintStatementProducesCanonicalSortedUnions() {
        UUID run = reviewRun(alice, repoA, "RUNNING");

        assertThat(jdbc.update(RECORD_TAINT, "UNTRUSTED_REPO_CONTENT", run, "w1")).isEqualTo(1);
        assertThat(runTaint(run)).isEqualTo("{UNTRUSTED_REPO_CONTENT}");

        assertThat(jdbc.update(RECORD_TAINT, "UNTRUSTED_REPO_CONTENT,INJECTION_SUSPECTED", run, "w1")).isEqualTo(1);
        assertThat(jdbc.update(RECORD_TAINT, "SECRET_MASKED", run, "w1")).isEqualTo(1);
        assertThat(jdbc.update(RECORD_TAINT, "INJECTION_SUSPECTED,HIDDEN_TEXT", run, "w1")).isEqualTo(1);

        assertThat(runTaint(run)).isEqualTo("{HIDDEN_TEXT,INJECTION_SUSPECTED,SECRET_MASKED,UNTRUSTED_REPO_CONTENT}");
        assertThat(jdbc.queryForObject("SELECT array_ndims(taint_labels) || ':' || array_lower(taint_labels, 1)"
                + " FROM agent_runs WHERE id = ?", String.class, run)).isEqualTo("1:1");
        // another worker id never matches (the lease fence)
        assertThat(jdbc.update(RECORD_TAINT, "HIDDEN_TEXT", run, "w2")).isZero();
    }

    @Test
    void runTaintAcceptsEmptyAndNormalOneDimensionalArrays() {
        for (String ok : List.of("'{}'", "ARRAY[]::text[]", "'{{}}'", "string_to_array('', ',')",
                "'{HIDDEN_TEXT,SECRET_MASKED}'", "'[1:2]={HIDDEN_TEXT,SECRET_MASKED}'")) {
            UUID run = reviewRun(alice, repoA, "COMPLETED");
            assertThatCode(() -> jdbc.update("UPDATE agent_runs SET taint_labels = " + ok + " WHERE id = ?", run))
                    .as(ok).doesNotThrowAnyException();
        }
    }

    @Test
    void runTaintRejectsNonCanonicalShapes() {
        for (String bad : List.of("'{{HIDDEN_TEXT}}'", "'{{HIDDEN_TEXT,SECRET_MASKED},{SECRET_MASKED,HIDDEN_TEXT}}'",
                "'[0:0]={HIDDEN_TEXT}'", "'[2:3]={HIDDEN_TEXT,SECRET_MASKED}'")) {
            UUID run = reviewRun(alice, repoA, "COMPLETED");
            rejects(CHECK, "chk_agent_runs_taint_labels_shape", null,
                    () -> jdbc.update("UPDATE agent_runs SET taint_labels = " + bad + " WHERE id = ?", run));
        }
        // also enforced on INSERT
        rejects(CHECK, "chk_agent_runs_taint_labels_shape", null, () -> jdbc.update(
                "INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps, taint_labels)"
                        + " VALUES (?, ?, ?, 'rev', 3, 'QUEUED', 8, '[0:0]={HIDDEN_TEXT}')",
                UUID.randomUUID(), alice, repoA));
    }

    @Test
    void runTaintRejectsNullElementsUnknownLabelsAndNull() {
        UUID run = reviewRun(alice, repoA, "COMPLETED");
        rejects(CHECK, "chk_agent_runs_taint_labels", null,
                () -> jdbc.update("UPDATE agent_runs SET taint_labels = '{HIDDEN_TEXT,NULL}' WHERE id = ?", run));
        rejects(CHECK, "chk_agent_runs_taint_labels", null,
                () -> jdbc.update("UPDATE agent_runs SET taint_labels = '{FOO}' WHERE id = ?", run));
        rejects(NOT_NULL, null, null,
                () -> jdbc.update("UPDATE agent_runs SET taint_labels = NULL WHERE id = ?", run));
        assertThat(runTaint(run)).isEqualTo("{}");
    }

    // ------------------------------------------------------------------ C. approvals arrays (INSERT)

    @Test
    void aPart8InsertWithoutTheNewColumnsStoresEmptyDefaults() {
        UUID approval = insertPart8(actionRun(sourceA, "RUNNING"), alice, repoA);
        assertThat(arrays(approval)).isEqualTo("{}|{}");
    }

    @Test
    void explicitEmptyArraysAreAccepted() {
        for (String empty : List.of("'{}'", "ARRAY[]::text[]", "'{{}}'", "string_to_array('', ',')")) {
            assertThat(arrays(insertWith(empty, empty))).as(empty).isEqualTo("{}|{}");
        }
    }

    @Test
    void normalOneDimensionalArraysAreStoredExactly() {
        UUID approval = insertWith("'{INJECTION_SUSPECTED,UNTRUSTED_REPO_CONTENT}'", "'{EXTERNAL_LINK,MENTION}'");
        assertThat(arrays(approval)).isEqualTo("{INJECTION_SUSPECTED,UNTRUSTED_REPO_CONTENT}|{EXTERNAL_LINK,MENTION}");
        assertThat(arrays(insertWith("'[1:1]={HIDDEN_TEXT}'", "'{HIDDEN_TEXT}'"))).isEqualTo("{HIDDEN_TEXT}|{HIDDEN_TEXT}");
    }

    @Test
    void twoDimensionalArraysAreRejected() {
        rejects(CHECK, null, "must be one-dimensional", () -> insertWith("'{{UNTRUSTED_REPO_CONTENT}}'", "'{}'"));
        rejects(CHECK, null, "must be one-dimensional", () -> insertWith("'{}'", "'{{MENTION}}'"));
    }

    @Test
    void nonDefaultLowerBoundsAreRejected() {
        rejects(CHECK, null, "must start at index 1", () -> insertWith("'[0:0]={HIDDEN_TEXT}'", "'{}'"));
        rejects(CHECK, null, "must start at index 1", () -> insertWith("'{}'", "'[2:2]={MENTION}'"));
    }

    @Test
    void nullArraysAreRejected() {
        rejects(CHECK, null, "must not be NULL", () -> insertWith("NULL", "'{}'"));
        rejects(CHECK, null, "must not be NULL", () -> insertWith("'{}'", "NULL"));
    }

    @Test
    void nullElementsAreRejected() {
        rejects(CHECK, null, "must not contain NULL", () -> insertWith("'{UNTRUSTED_REPO_CONTENT,NULL}'", "'{}'"));
        rejects(CHECK, null, "must not contain NULL", () -> insertWith("'{}'", "'{NULL}'"));
    }

    @Test
    void duplicatesAreRejected() {
        rejects(CHECK, null, "must not contain duplicates", () -> insertWith("'{SECRET_MASKED,SECRET_MASKED}'", "'{}'"));
        rejects(CHECK, null, "must not contain duplicates", () -> insertWith("'{}'", "'{MENTION,MENTION}'"));
    }

    @Test
    void unknownValuesAreRejectedByTheCheckConstraints() {
        rejects(CHECK, "chk_approvals_taint_labels", null, () -> insertWith("'{FOO}'", "'{}'"));
        rejects(CHECK, "chk_approvals_risk_flags", null, () -> insertWith("'{}'", "'{FOO}'"));
    }

    // ------------------------------------------------------------------ D. ACTION-run ownership (V7 foreign key)

    @Test
    void runningAndWaitingApprovalActionRunsMayPropose() {
        assertThatCode(() -> insertPart8(actionRun(sourceA, "RUNNING"), alice, repoA)).doesNotThrowAnyException();
        assertThatCode(() -> insertPart8(actionRun(sourceA, "WAITING_APPROVAL"), alice, repoA)).doesNotThrowAnyException();
    }

    @Test
    void finishedActionRunsCannotPropose() {
        for (String status : List.of("COMPLETED", "FAILED")) {
            UUID run = actionRun(sourceA, status);
            rejects(CHECK, null, "approvals can only be proposed by a RUNNING action run",
                    () -> insertPart8(run, alice, repoA));
        }
    }

    @Test
    void aReviewRunOfTheSameOwnerAndRepositoryIsRejectedByTheForeignKey() {
        for (String status : List.of("RUNNING", "COMPLETED")) {
            UUID review = reviewRun(alice, repoA, status);
            rejects(FOREIGN_KEY, "fk_approvals_run_owner", null, () -> insertPart8(review, alice, repoA));
        }
    }

    @Test
    void foreignCrossRepositoryMismatchedAndUnknownRunsAreRejectedByTheForeignKey() {
        UUID bobs = actionRun(sourceC, "RUNNING");
        rejects(FOREIGN_KEY, "fk_approvals_run_owner", null, () -> insertPart8(bobs, alice, repoA));   // foreign user
        UUID otherRepo = actionRun(sourceB, "RUNNING");
        rejects(FOREIGN_KEY, "fk_approvals_run_owner", null, () -> insertPart8(otherRepo, alice, repoA)); // cross-repository
        UUID alices = actionRun(sourceA, "RUNNING");
        rejects(FOREIGN_KEY, "fk_approvals_run_owner", null, () -> insertPart8(alices, bob, repoA));  // mismatched user
        rejects(FOREIGN_KEY, "fk_approvals_run_owner", null, () -> insertPart8(UUID.randomUUID(), alice, repoA));
    }

    @Test
    void runKindCannotBeWritten() {
        UUID review = reviewRun(alice, repoA, "RUNNING");
        rejects(GENERATED, null, null, () -> jdbc.update("""
                INSERT INTO approvals (id, run_id, user_id, repo_id, run_kind, action_type, title, body, payload_sha256,
                                       expires_at)
                VALUES (?, ?, ?, ?, 'REVIEW', 'CREATE_ISSUE', 'Title', 'Body', ?, clock_timestamp() + interval '1 hour')""",
                UUID.randomUUID(), review, alice, repoA, HASH));
    }

    @Test
    void aNewApprovalMustBePendingUndecidedAndUnexpired() {
        UUID run = actionRun(sourceA, "RUNNING");
        rejects(CHECK, null, "must be PENDING and undecided", () -> jdbc.update("""
                INSERT INTO approvals (id, run_id, user_id, repo_id, action_type, title, body, payload_sha256, status,
                                       decided_by, decided_at, expires_at)
                VALUES (?, ?, ?, ?, 'CREATE_ISSUE', 'Title', 'Body', ?, 'APPROVED', ?, clock_timestamp(),
                        clock_timestamp() + interval '1 hour')""", UUID.randomUUID(), run, alice, repoA, HASH, alice));
        rejects(CHECK, null, "must not already be expired",
                () -> insertWith("'{}'", "'{}'", "clock_timestamp() - interval '1 second'"));
    }

    // ------------------------------------------------------------------ E. V7 decisions, expiry, delete + Part 9 immutability

    @Test
    void pendingApprovalsCanBeApprovedOrRejectedOnce() {
        UUID approved = tainted();
        UUID rejected = tainted();
        approve(approved);
        assertThat(jdbc.update("UPDATE approvals SET status = 'REJECTED', decided_by = user_id,"
                + " decided_at = clock_timestamp() WHERE id = ?", rejected)).isEqualTo(1);

        rejects(CHECK, null, "approval is already decided",
                () -> jdbc.update("UPDATE approvals SET status = 'REJECTED' WHERE id = ?", approved));
        rejects(CHECK, null, "approval is already decided",
                () -> jdbc.update("UPDATE approvals SET status = 'APPROVED' WHERE id = ?", rejected));
        assertThat(arrays(approved)).isEqualTo("{INJECTION_SUSPECTED,UNTRUSTED_REPO_CONTENT}|{MENTION}");
    }

    @Test
    void taintLabelsAndRiskFlagsAreImmutable() {
        UUID pending = tainted();
        for (String change : List.of(
                "taint_labels = '{INJECTION_SUSPECTED,UNTRUSTED_REPO_CONTENT,HIDDEN_TEXT}'",
                "taint_labels = '{}'",
                "taint_labels = '{UNTRUSTED_REPO_CONTENT,INJECTION_SUSPECTED}'",    // same labels, other order
                "risk_flags = '{}'",
                "risk_flags = '{MENTION,EXTERNAL_LINK}'")) {
            rejects(PRIVILEGE, null, "approval payload is immutable",
                    () -> jdbc.update("UPDATE approvals SET " + change + " WHERE id = ?", pending));
        }
        UUID approved = tainted();
        approve(approved);
        rejects(PRIVILEGE, null, "approval payload is immutable",
                () -> jdbc.update("UPDATE approvals SET risk_flags = '{}' WHERE id = ?", approved));
        rejects(PRIVILEGE, null, "approval payload is immutable",
                () -> jdbc.update("UPDATE approvals SET taint_labels = '{}' WHERE id = ?", approved));
        assertThat(arrays(pending)).isEqualTo("{INJECTION_SUSPECTED,UNTRUSTED_REPO_CONTENT}|{MENTION}");
    }

    @Test
    void theV7PayloadIsStillImmutable() {
        UUID pending = tainted();
        rejects(PRIVILEGE, null, "approval payload is immutable",
                () -> jdbc.update("UPDATE approvals SET body = 'changed' WHERE id = ?", pending));
        rejects(PRIVILEGE, null, "approval payload is immutable",
                () -> jdbc.update("UPDATE approvals SET expires_at = expires_at + interval '1 day' WHERE id = ?", pending));
    }

    @Test
    void expiryRulesAreUnchanged() throws Exception {
        UUID early = tainted();
        rejects(CHECK, null, "approval has not expired yet", () -> jdbc.update(
                "UPDATE approvals SET status = 'EXPIRED', decided_at = clock_timestamp() WHERE id = ?", early));

        UUID shortLived = insertWith("'{UNTRUSTED_REPO_CONTENT}'", "'{}'", "clock_timestamp() + interval '1 second'");
        Thread.sleep(1_400);
        rejects(CHECK, null, "approval has expired", () -> jdbc.update("UPDATE approvals SET status = 'APPROVED',"
                + " decided_by = user_id, decided_at = clock_timestamp() WHERE id = ?", shortLived));
        rejects(CHECK, null, "approval has expired", () -> jdbc.update("UPDATE approvals SET status = 'REJECTED',"
                + " decided_by = user_id, decided_at = clock_timestamp() WHERE id = ?", shortLived));
        assertThat(jdbc.update("UPDATE approvals SET status = 'EXPIRED', decided_at = clock_timestamp() WHERE id = ?",
                shortLived)).isEqualTo(1);
    }

    @Test
    void approvalsCannotBeDeletedOrTruncated() {
        UUID pending = tainted();
        UUID approved = tainted();
        approve(approved);
        rejects(PRIVILEGE, null, "approvals cannot be deleted",
                () -> jdbc.update("DELETE FROM approvals WHERE id = ?", pending));
        rejects(PRIVILEGE, null, "approvals cannot be deleted",
                () -> jdbc.update("DELETE FROM approvals WHERE id = ?", approved));
        rejects(PRIVILEGE, null, "approvals cannot be truncated", () -> jdbc.execute("TRUNCATE approvals CASCADE"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM approvals WHERE id IN (?, ?)", Integer.class,
                pending, approved)).isEqualTo(2);
    }

    // ------------------------------------------------------------------ F. outbox (V7, untouched)

    @Test
    void outboxInsertRulesAreUnchanged() {
        UUID pending = tainted();
        rejects(CHECK, null, "outbox rows require an APPROVED approval", () -> jdbc.update(
                "INSERT INTO outbox (approval_id, payload_sha256, max_attempts) VALUES (?, ?, 5)", pending, HASH));

        UUID approved = tainted();
        approve(approved);
        rejects(FOREIGN_KEY, "fk_outbox_approval", null, () -> jdbc.update(
                "INSERT INTO outbox (approval_id, payload_sha256, max_attempts) VALUES (?, ?, 5)", approved, "b".repeat(64)));
        rejects(CHECK, null, "a new outbox row must be PENDING", () -> jdbc.update(
                "INSERT INTO outbox (approval_id, payload_sha256, max_attempts, status, attempts) VALUES (?, ?, 5, 'IN_PROGRESS', 1)",
                approved, HASH));
        assertThatCode(() -> outboxRow(approved)).doesNotThrowAnyException();
    }

    @Test
    void outboxRowsStayImmutableUndeletableAndLeaseGuarded() throws Exception {
        UUID approved = tainted();
        approve(approved);
        long id = outboxRow(approved);
        UUID other = tainted();
        approve(other);

        rejects(PRIVILEGE, null, "outbox approval, payload hash and limits are immutable",
                () -> jdbc.update("UPDATE outbox SET approval_id = ? WHERE id = ?", other, id));
        rejects(PRIVILEGE, null, "outbox rows cannot be deleted", () -> jdbc.update("DELETE FROM outbox WHERE id = ?", id));
        rejects(PRIVILEGE, null, "outbox cannot be truncated", () -> jdbc.execute("TRUNCATE outbox"));

        // a lease token must be a fresh lower-case UUID
        rejects(CHECK, "chk_outbox_worker_id_token", null, () -> jdbc.update("UPDATE outbox SET status = 'IN_PROGRESS',"
                + " attempts = 1, worker_id = 'w', lease_expires_at = clock_timestamp() + interval '1 minute' WHERE id = ?", id));

        // re-leasing an expired lease with the SAME token is refused
        String token = UUID.randomUUID().toString();
        assertThat(jdbc.update("UPDATE outbox SET status = 'IN_PROGRESS', attempts = 1, worker_id = ?,"
                + " lease_expires_at = clock_timestamp() + interval '300 milliseconds' WHERE id = ?", token, id)).isEqualTo(1);
        Thread.sleep(700);
        rejects(CHECK, null, "every claim must use a new lease token", () -> jdbc.update("UPDATE outbox SET attempts = 2,"
                + " lease_expires_at = clock_timestamp() + interval '1 minute' WHERE id = ? AND worker_id = ?", id, token));
    }
}
