package in.CodeSentinel.CodeSentinel_AI.agent;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Part 10 Stage 2: per-run token budgets and crash-safe run spend against the REAL V1–V9 schema.
 *
 * <p>Same opt-in and safety gates as {@link AgentRunRepositoryPostgresIT}: a single loopback host, a
 * {@code *_migration_test} database that the server confirms, and an EMPTY database before Flyway. Never
 * codesentinel_db.
 */
@EnabledIfSystemProperty(named = AgentRunsMigrationIT.URL_PROPERTY, matches = "(?s).*")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RunTokenAccountingPostgresIT {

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
    private static final String W = "it-worker-a";
    private static final String W2 = "it-worker-b";

    private final AtomicLong ids = new AtomicLong(90_000);
    private MigrateResult migration;
    private JdbcTemplate jdbc;
    private AgentRunRepository runs;
    private long user;
    private long repo;

    @BeforeAll
    void verifyTargetMigrateAndWire() throws Exception {
        String url = System.getProperty(AgentRunsMigrationIT.URL_PROPERTY);
        AgentRunsMigrationIT.TestDatabase target = AgentRunsMigrationIT.validateUrl(url);
        String dbUser = AgentRunsMigrationIT.requireUser(System.getProperty(AgentRunsMigrationIT.USER_PROPERTY));
        String password = System.getenv(AgentRunsMigrationIT.PASSWORD_ENV);
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url);
        dataSource.setConnectionProperties(AgentRunsMigrationIT.connectionProperties(dbUser, password));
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
        runs = new AgentRunRepository(jdbc, JsonMapper.builder().build(), new DataSourceTransactionManager(dataSource));

        long n = ids.incrementAndGet();
        user = jdbc.queryForObject("INSERT INTO users (github_id, login) VALUES (?, ?) RETURNING id", Long.class,
                n, "user" + n);
        repo = jdbc.queryForObject("""
                INSERT INTO repos (user_id, github_repo_id, full_name, default_branch, is_private, status, last_indexed_sha)
                VALUES (?, ?, 'o/r', 'main', false, 'READY', ?) RETURNING id""", Long.class, user, n, "a".repeat(40));
    }

    private Map<String, Object> run(UUID id) {
        return jdbc.queryForMap("SELECT status, total_tokens, error_code, worker_id, token_budget FROM agent_runs"
                + " WHERE id = ?", id);
    }

    @Test
    void v1ToV10Applied() {
        assertThat(migration.success).isTrue();
        assertThat(migration.migrationsExecuted)   // Phase O0: was 10 (V10 newest); V11-V13 came in Phases J and K
                .isEqualTo(MigrationFiles.count());
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).endsWith("_migration_test");
    }

    @Test
    void aRunBudgetIsStoredAndReadBackAndTheMinimumIsEnforced() {
        UUID own = runs.insertQueued(user, repo, "Review PR #3", 3, 8, 8_000);
        UUID configured = runs.insertQueued(user, repo, "Review PR #3", 3, 8, null);

        assertThat(runs.findTokenBudget(own)).contains(8_000);
        assertThat(runs.findTokenBudget(configured)).isEmpty();
        assertThat(runs.findTokenBudget(UUID.randomUUID())).isEmpty();
        assertThat(run(configured).get("token_budget")).isNull();
        assertThatThrownBy(() -> runs.insertQueued(user, repo, "Review PR #3", 3, 8, 7_999))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** A COMPLETED review run of {@code owner} with the given token budget (null = the configured default). */
    private UUID completedReview(long owner, long repoId, Integer budget) {
        UUID id = runs.insertQueued(owner, repoId, "Review PR #3", 3, 8, budget);
        jdbc.update("UPDATE agent_runs SET status = 'COMPLETED', finished_at = now() WHERE id = ?", id);
        return id;
    }

    private int runCount() {
        return jdbc.queryForObject("SELECT count(*) FROM agent_runs", Integer.class);
    }

    @Test
    void anActionRunInheritsAFreshCopyOfItsSourceReviewsBudget() {
        for (int budget : new int[]{8_000, 12_345, 1_000_000}) {
            UUID review = completedReview(user, repo, budget);
            UUID action = runs.insertQueuedAction(user, repo, "Open an issue", 3, 2, review);

            assertThat(runs.findTokenBudget(action)).as("budget " + budget).contains(budget);
            Map<String, Object> a = run(action);
            assertThat(a.get("token_budget")).isEqualTo(budget);
            assertThat(a.get("total_tokens")).isNull();                   // a fresh cap: nothing spent yet
            assertThat(a.get("status")).isEqualTo("QUEUED");
            assertThat(jdbc.queryForObject("SELECT run_kind || ':' || source_run_id FROM agent_runs WHERE id = ?",
                    String.class, action)).isEqualTo("ACTION:" + review);
        }
    }

    @Test
    void aReviewOnTheConfiguredDefaultGivesAnActionRunOnTheConfiguredDefault() {
        UUID review = completedReview(user, repo, null);
        UUID action = runs.insertQueuedAction(user, repo, "Open an issue", 3, 2, review);
        assertThat(runs.findTokenBudget(action)).isEmpty();
        assertThat(run(action).get("token_budget")).isNull();
    }

    @Test
    void aForeignOrMissingSourceInsertsNothing() {
        UUID review = completedReview(user, repo, 8_000);
        long n = ids.incrementAndGet();
        long other = jdbc.queryForObject("INSERT INTO users (github_id, login) VALUES (?, ?) RETURNING id", Long.class,
                n, "user" + n);
        int before = runCount();

        // another user cannot base an action run on (or copy the budget of) someone else's review
        assertThatThrownBy(() -> runs.insertQueuedAction(other, repo, "Open an issue", 3, 2, review))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> runs.insertQueuedAction(user, repo, "Open an issue", 3, 2, UUID.randomUUID()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(runCount()).isEqualTo(before);
    }

    @Test
    void theV7SourceRulesStillApplyToTheInheritingInsert() {
        // a review that is not COMPLETED is refused by fk_agent_runs_source_owner (V7), exactly as before
        UUID queued = runs.insertQueued(user, repo, "Review PR #3", 3, 8, 8_000);
        int before = runCount();
        assertThatThrownBy(() -> runs.insertQueuedAction(user, repo, "Open an issue", 3, 2, queued))
                .isInstanceOf(DataAccessException.class);
        assertThat(runCount()).isEqualTo(before);
    }

    @Test
    void onlyTheOwningWorkerWithALiveLeaseCanRecordSpend() {
        UUID id = runs.insertQueued(user, repo, "Review PR #3", 3, 8, 8_000);
        assertThat(runs.claimQueued(id, W, Duration.ofMinutes(5), "m")).isTrue();

        assertThat(runs.recordTokensUsed(id, W, 940)).isTrue();
        assertThat(runs.recordTokensUsed(id, W2, 99_999)).isFalse();     // not the owner
        assertThat(run(id).get("total_tokens")).isEqualTo(940);
        assertThat(runs.recordTokensUsed(id, W, 2_290)).isTrue();
        assertThat(run(id).get("total_tokens")).isEqualTo(2_290);
    }

    @Test
    void aCrashedWorkersSpendSurvivesRecoveryAndCannotBeOverwrittenOrChargedTwice() throws Exception {
        UUID id = runs.insertQueued(user, repo, "Review PR #3", 3, 8, null);
        assertThat(runs.claimQueued(id, W, Duration.ofSeconds(1), "m")).isTrue();
        assertThat(runs.recordTokensUsed(id, W, 2_290)).isTrue();          // spend recorded after each settled call
        Thread.sleep(1_600);                                               // the worker "crashes": its lease expires

        List<UUID> recovered = runs.recoverExpired(W2, 20);
        assertThat(recovered).contains(id);
        Map<String, Object> after = run(id);
        assertThat(after.get("status")).isEqualTo("FAILED");
        assertThat(after.get("error_code")).isEqualTo("WORKER_LOST");
        assertThat(after.get("total_tokens")).isEqualTo(2_290);            // nothing lost

        // the stale worker can neither add spend nor finish the run (no double count, no overwrite)
        assertThat(runs.recordTokensUsed(id, W, 5_000)).isFalse();
        assertThat(runs.finishOwned(id, W, AgentRunStatus.COMPLETED, 9_999, null, null)).isFalse();
        assertThat(run(id).get("total_tokens")).isEqualTo(2_290);
        // and recovery never re-queues it, so the work (and its cost) is not repeated
        assertThat(runs.claimQueued(id, W2, Duration.ofMinutes(5), "m")).isFalse();
    }
}
