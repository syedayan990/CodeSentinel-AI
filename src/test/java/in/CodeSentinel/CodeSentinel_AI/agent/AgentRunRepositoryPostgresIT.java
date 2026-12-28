package in.CodeSentinel.CodeSentinel_AI.agent;

import in.CodeSentinel.CodeSentinel_AI.agent.github.GitHubPrClient;
import in.CodeSentinel.CodeSentinel_AI.agent.review.ReviewReport;
import in.CodeSentinel.CodeSentinel_AI.agent.tools.IndexedCodeSearch;
import in.CodeSentinel.CodeSentinel_AI.agent.tools.RepoTools;
import in.CodeSentinel.CodeSentinel_AI.rag.KeywordQueryBuilder;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Executes the Step 4 and Step 6 SQL ({@link AgentRunRepository}, {@link IndexedCodeSearch}, and the
 * database paths of {@link RepoTools}) against REAL PostgreSQL: a real DataSource, JdbcTemplate and
 * transaction manager, with V1–V5 applied by Flyway to an EMPTY DISPOSABLE database.
 *
 * <p>Opt-in only (same property and the same guards as {@link AgentRunsMigrationIT}, reused, not copied):
 * the URL must be a single loopback host and a {@code *_migration_test} database; the connected server must
 * report that database, a loopback address and the URL's port; and the database must be empty before Flyway
 * runs. Nothing here starts Spring Boot or reads the application's datasource. GitHub is a Mockito stub
 * (no network); the database is never mocked. Tests commit data (REQUIRES_NEW cannot be rolled back from
 * outside), so each test creates its own users and repositories.
 *
 * <pre>
 * .\mvnw.cmd -o test "-Dtest=AgentRunRepositoryPostgresIT" "-Dsurefire.failIfNoSpecifiedTests=false"
 *     "-Dcodesentinel.migration.test.url=jdbc:postgresql://localhost:55432/agent_repo_migration_test"
 *     "-Dcodesentinel.migration.test.user=..."
 * </pre>
 */
@EnabledIfSystemProperty(named = AgentRunsMigrationIT.URL_PROPERTY, matches = "(?s).*")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AgentRunRepositoryPostgresIT {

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

    private static final String HEAD = "a".repeat(40);
    private static final String W = "it-worker-1";
    private static final String W2 = "it-worker-2";
    private static final java.time.Duration LEASE = java.time.Duration.ofMinutes(5);
    private static final String BASE = "b".repeat(40);
    private static final String OLD = "c".repeat(40);
    private static final String EMBEDDING = "[" + "0.1,".repeat(1535) + "0.1]";

    private final AtomicLong ids = new AtomicLong(10_000);
    private DriverManagerDataSource dataSource;
    private DataSourceTransactionManager tm;
    private JdbcTemplate jdbc;
    private JsonMapper json;
    private AgentRunRepository runs;
    private IndexedCodeSearch search;
    private MigrateResult migration;

    @BeforeAll
    void verifyTargetMigrateAndWire() throws Exception {
        String url = System.getProperty(AgentRunsMigrationIT.URL_PROPERTY);
        AgentRunsMigrationIT.TestDatabase target = AgentRunsMigrationIT.validateUrl(url);    // before any connection
        String user = AgentRunsMigrationIT.requireUser(System.getProperty(AgentRunsMigrationIT.USER_PROPERTY));
        String password = System.getenv(AgentRunsMigrationIT.PASSWORD_ENV);
        dataSource = new DriverManagerDataSource(url);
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

        // the project's JsonMapper exactly as Spring Boot configures it (Jackson auto-configuration only)
        AtomicReference<JsonMapper> mapper = new AtomicReference<>();
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
                .run(ctx -> mapper.set(ctx.getBean(JsonMapper.class)));
        json = mapper.get();

        tm = new DataSourceTransactionManager(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        runs = new AgentRunRepository(jdbc, json, tm);
        // IndexedCodeSearch with its own @Transactional(readOnly = true), applied as Spring's proxy would
        ProxyFactory pf = new ProxyFactory(new IndexedCodeSearch(jdbc));
        pf.setProxyTargetClass(true);
        pf.addAdvice(new TransactionInterceptor(tm, new AnnotationTransactionAttributeSource()));
        search = (IndexedCodeSearch) pf.getProxy();
    }

    // ------------------------------------------------------------------ fixtures

    private long user() {
        long n = ids.incrementAndGet();
        return jdbc.queryForObject("INSERT INTO users (github_id, login) VALUES (?, ?) RETURNING id", Long.class,
                n, "user" + n);
    }

    private long repo(long userId, String status, String lastIndexedSha) {
        long n = ids.incrementAndGet();
        return jdbc.queryForObject("""
                INSERT INTO repos (user_id, github_repo_id, full_name, default_branch, is_private, status, last_indexed_sha)
                VALUES (?, ?, ?, 'main', false, ?, ?) RETURNING id""", Long.class,
                userId, n, "owner" + n + "/repo", status, lastIndexedSha);
    }

    private void chunk(long repoId, String commit, String path, String symbol, int start, int end, String content) {
        jdbc.update("""
                INSERT INTO code_chunks (repo_id, file_path, language, chunk_type, symbol_name, start_line, end_line,
                                         content, content_hash, commit_sha, embedding_model, embedding)
                VALUES (?, ?, 'java', 'METHOD', ?, ?, ?, ?, ?, ?, 'text-embedding-3-small', ?::vector)""",
                repoId, path, symbol, start, end, content, "0".repeat(64), commit, EMBEDDING);
    }

    private UUID runningRun(long userId, long repoId, int maxSteps) {
        UUID run = runs.insertQueued(userId, repoId, "Review PR #3", 3, maxSteps);
        assertThat(runs.claimQueued(run, W, LEASE, "gpt-5.4-mini")).isTrue();
        return run;
    }

    private static String sqlState(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof SQLException s && s.getSQLState() != null) {
                return s.getSQLState();
            }
        }
        return null;
    }

    private Map<String, Object> stepRow(long stepId) {
        return jdbc.queryForMap("SELECT id, run_id, step_no, status, output_chars, duration_ms, error_code, input::text AS input"
                + " FROM agent_steps WHERE id = ?", stepId);
    }

    private int stepsUsed(UUID run) {
        return jdbc.queryForObject("SELECT steps_used FROM agent_runs WHERE id = ?", Integer.class, run);
    }

    private int stepCount(UUID run) {
        return jdbc.queryForObject("SELECT count(*) FROM agent_steps WHERE run_id = ?", Integer.class, run);
    }

    private static ReviewReport report() {
        return new ReviewReport("Two issues found.", List.of(
                new ReviewReport.ValidatedFinding("src/A.java", 12, ReviewReport.Scope.LINE, ReviewReport.Severity.HIGH,
                        "SQL built by concatenation", "User input reaches the query.", "Use a bound parameter."),
                new ReviewReport.ValidatedFinding("src/B.java", null, ReviewReport.Scope.FILE, ReviewReport.Severity.LOW,
                        "Missing test", null, null)),
                new ReviewReport.Validation(4, 2, Map.of("FILE_NOT_IN_PR", 1, "DUPLICATE", 1), false));
    }

    private RepoTools tools(long userId, UUID run, long repoId, int steps, GitHubPrClient github) {
        AgentProperties props = new AgentProperties(null, null, null, null, null, null, null, null, 3, null, null);
        return new RepoTools(new RepoTools.Context(userId, run, W, repoId, "owner/repo", 3, HEAD, BASE,
                Set.of("src/A.java"), true), new StepBudget(steps), props, github, runs, search,
                new KeywordQueryBuilder(), json);
    }

    private JsonNode parse(String s) {
        return json.readTree(s);
    }

    // ------------------------------------------------------------------ setup sanity

    @Test
    void v1ToV10WereAppliedToTheDisposableDatabase() {
        assertThat(migration.success).isTrue();
        assertThat(migration.migrationsExecuted)   // Phase O0: was 10 (V10 newest); V11-V13 came in Phases J and K
                .isEqualTo(MigrationFiles.count());
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).endsWith("_migration_test");
    }

    // ------------------------------------------------------------------ runs

    @Test
    void runLifecycleWithReviewReportJsonbRoundTrip() {
        long alice = user();
        long bob = user();
        long repo = repo(alice, "READY", BASE);
        UUID run = runs.insertQueued(alice, repo, "Review PR #3", 3, 8);

        AgentRunRepository.RunRow queued = runs.findRun(run, alice).orElseThrow();
        assertThat(queued.status()).isEqualTo(AgentRunStatus.QUEUED);
        assertThat(queued.goal()).isEqualTo("Review PR #3");
        assertThat(queued.prNumber()).isEqualTo(3);
        assertThat(queued.maxSteps()).isEqualTo(8);
        assertThat(queued.stepsUsed()).isZero();
        assertThat(queued.createdAt()).isNotNull();
        // nullable run fields stay null
        assertThat(queued.totalTokens()).isNull();
        assertThat(queued.model()).isNull();
        assertThat(queued.resultJson()).isNull();
        assertThat(queued.errorCode()).isNull();
        assertThat(queued.startedAt()).isNull();
        assertThat(queued.finishedAt()).isNull();

        assertThat(runs.findRun(run, bob)).isEmpty();
        assertThat(runs.findSteps(run, bob)).isEmpty();

        assertThat(runs.claimQueued(run, W, LEASE, "gpt-5.4-mini")).isTrue();
        AgentRunRepository.RunRow running = runs.findRun(run, alice).orElseThrow();
        assertThat(running.status()).isEqualTo(AgentRunStatus.RUNNING);
        assertThat(running.model()).isEqualTo("gpt-5.4-mini");
        assertThat(running.startedAt()).isNotNull();

        ReviewReport report = report();
        assertThat(runs.finishOwned(run, W, AgentRunStatus.COMPLETED, 12_345, report, null)).isTrue();
        AgentRunRepository.RunRow done = runs.findRun(run, alice).orElseThrow();
        assertThat(done.status()).isEqualTo(AgentRunStatus.COMPLETED);
        assertThat(done.totalTokens()).isEqualTo(12_345);
        assertThat(done.finishedAt()).isNotNull();
        assertThat(done.errorCode()).isNull();
        assertThat(jdbc.queryForObject("SELECT jsonb_typeof(result) FROM agent_runs WHERE id = ?", String.class, run))
                .isEqualTo("object");
        assertThat(json.readValue(done.resultJson(), ReviewReport.class)).isEqualTo(report);
        JsonNode stored = parse(done.resultJson());
        assertThat(stored.get("findings").size()).isEqualTo(2);
        assertThat(stored.get("findings").get(0).get("severity").asString()).isEqualTo("HIGH");
        assertThat(stored.get("findings").get(1).get("line").isNull()).isTrue();
        assertThat(stored.get("validation").get("rejected").get("DUPLICATE").asInt()).isEqualTo(1);
        // through PostgreSQL's own JSONB operators, too
        assertThat(jdbc.queryForObject("SELECT result->'findings'->0->>'file' FROM agent_runs WHERE id = ?", String.class, run))
                .isEqualTo("src/A.java");
    }

    @Test
    void everyTerminalStatusIsPersisted() {
        long alice = user();
        long repo = repo(alice, "READY", BASE);
        for (AgentRunStatus status : List.of(AgentRunStatus.COMPLETED, AgentRunStatus.INCOMPLETE,
                AgentRunStatus.STEP_LIMIT_REACHED, AgentRunStatus.BUDGET_EXCEEDED, AgentRunStatus.FAILED)) {
            UUID run = runningRun(alice, repo, 4);
            AgentErrorCode code = status == AgentRunStatus.FAILED ? AgentErrorCode.GITHUB_UNAVAILABLE : null;
            runs.finishOwned(run, W, status, null, status == AgentRunStatus.INCOMPLETE ? report() : null, code);
            AgentRunRepository.RunRow row = runs.findRun(run, alice).orElseThrow();
            assertThat(row.status()).as(status.name()).isEqualTo(status);
            assertThat(row.errorCode()).isEqualTo(code == null ? null : code.name());
            assertThat(row.totalTokens()).isNull();
            assertThat(row.resultJson() == null).isEqualTo(status != AgentRunStatus.INCOMPLETE);
        }
        UUID queued = runs.insertQueued(alice, repo, "Review PR #3", 3, 4);
        assertThat(runs.failQueued(queued, alice, AgentErrorCode.AGENT_BUSY)).isTrue();   // QUEUED -> FAILED, never claimed
        assertThat(runs.findRun(queued, alice).orElseThrow().status()).isEqualTo(AgentRunStatus.FAILED);
    }

    @Test
    void ownershipIsEnforcedByPostgresAndByTheLookups() {
        long alice = user();
        long bob = user();
        long aliceRepo = repo(alice, "READY", BASE);
        long bobRepo = repo(bob, "READY", BASE);

        assertThat(runs.insertQueued(alice, aliceRepo, "mine", 1, 1)).isNotNull();
        assertThatThrownBy(() -> runs.insertQueued(alice, bobRepo, "not mine", 1, 1))
                .satisfies(e -> assertThat(sqlState(e)).isEqualTo("23503"));   // fk_agent_runs_repo_owner

        assertThat(runs.findOwnedRepo(alice, aliceRepo)).contains(
                new AgentRunRepository.RepoRef(aliceRepo, jdbc.queryForObject(
                        "SELECT full_name FROM repos WHERE id = ?", String.class, aliceRepo), "READY", BASE));
        assertThat(runs.findOwnedRepo(alice, bobRepo)).isEmpty();
        assertThat(runs.findOwnedRepo(bob, bobRepo)).isPresent();
        assertThat(runs.findOwnedRepo(alice, 999_999_999L)).isEmpty();
    }

    @Test
    void everyRunWriteChecksItsRowCount() {
        long alice = user();
        long bob = user();
        long repo = repo(alice, "READY", BASE);
        UUID run = runs.insertQueued(alice, repo, "Review PR #3", 3, 4);
        assertThat(runs.claimQueued(UUID.randomUUID(), W, LEASE, "m")).isFalse();
        assertThat(runs.claimQueued(run, W, LEASE, "m")).isTrue();
        assertThat(runs.claimQueued(run, W2, LEASE, "m")).isFalse();           // already owned
        assertThat(runs.failQueued(run, alice, AgentErrorCode.AGENT_BUSY)).isFalse();   // no longer QUEUED
        assertThat(runs.renewLease(run, W2, LEASE)).isFalse();                  // not the owner
        assertThat(runs.finishOwned(run, W2, AgentRunStatus.COMPLETED, 1, null, null)).isFalse();
        assertThat(runs.finishOwned(run, W, AgentRunStatus.COMPLETED, 1, null, null)).isTrue();
        assertThat(runs.finishOwned(run, W, AgentRunStatus.FAILED, 1, null, null)).isFalse();   // terminal is final
        assertThat(runs.renewLease(run, W, LEASE)).isFalse();
        assertThat(runs.findRun(run, alice).orElseThrow().status()).isEqualTo(AgentRunStatus.COMPLETED);
        assertThat(runs.findRun(run, bob)).isEmpty();
    }
    // ------------------------------------------------------------------ steps

    @Test
    void stepsStartWithNullMetricsAndCompleteInTheSameRow() {
        long alice = user();
        UUID run = runningRun(alice, repo(alice, "READY", BASE), 8);
        AgentStepStatus[] terminals = {AgentStepStatus.OK, AgentStepStatus.ERROR, AgentStepStatus.REJECTED,
                AgentStepStatus.INTERRUPTED};
        for (int i = 0; i < terminals.length; i++) {
            int stepNo = i + 1;
            long stepId = runs.startStep(run, alice, W, stepNo, "readFile", Map.of("path", "src/A.java", "startLine", 1));
            Map<String, Object> started = stepRow(stepId);
            assertThat(started.get("status")).isEqualTo("STARTED");
            assertThat(started.get("output_chars")).isNull();          // SQL NULL, not 0
            assertThat(started.get("duration_ms")).isNull();
            assertThat(parse((String) started.get("input")).get("path").asString()).isEqualTo("src/A.java");
            assertThat(stepsUsed(run)).isEqualTo(stepNo);

            AgentErrorCode code = terminals[i] == AgentStepStatus.OK ? null : AgentErrorCode.NOT_FOUND;
            runs.completeStep(stepId, run, W, terminals[i], 1_234 + i, code, 56);
            Map<String, Object> done = stepRow(stepId);
            assertThat(done.get("id")).isEqualTo(stepId);
            assertThat(done.get("status")).isEqualTo(terminals[i].name());
            assertThat(done.get("output_chars")).isEqualTo(1_234 + i);
            assertThat(done.get("duration_ms")).isEqualTo(56);
            assertThat(done.get("error_code")).isEqualTo(code == null ? null : code.name());
            assertThat(stepCount(run)).isEqualTo(stepNo);              // completion never adds a row
        }
        List<AgentRunRepository.StepRow> steps = runs.findSteps(run, alice);
        assertThat(steps).extracting(AgentRunRepository.StepRow::stepNo).containsExactly(1, 2, 3, 4);
        assertThat(steps).extracting(AgentRunRepository.StepRow::status).containsExactly(terminals);
    }

    @Test
    void startedStepMapsNullMetricsToNull() {
        long alice = user();
        UUID run = runningRun(alice, repo(alice, "READY", BASE), 2);
        runs.startStep(run, alice, W, 1, "searchCode", Map.of("queryLength", 5, "queryHash", "0123456789abcdef"));
        AgentRunRepository.StepRow row = runs.findSteps(run, alice).get(0);
        assertThat(row.status()).isEqualTo(AgentStepStatus.STARTED);
        assertThat(row.outputChars()).isNull();
        assertThat(row.durationMs()).isNull();
        assertThat(row.errorCode()).isNull();
        assertThat(row.startedAt()).isNotNull();
    }

    @Test
    void invalidStepsAreRefusedAndLeaveNoTrace() {
        long alice = user();
        long bob = user();
        long repo = repo(alice, "READY", BASE);
        UUID run = runningRun(alice, repo, 2);
        long first = runs.startStep(run, alice, W, 1, "readFile", Map.of());

        // duplicate step number: unique violation, and the steps_used update rolls back with it
        assertThatThrownBy(() -> runs.startStep(run, alice, W, 1, "readFile", Map.of()))
                .satisfies(e -> assertThat(sqlState(e)).isEqualTo("23505"));
        // beyond the run's max_steps: refused by chk_agent_runs_steps_used before a row exists
        assertThatThrownBy(() -> runs.startStep(run, alice, W, 3, "readFile", Map.of()))
                .satisfies(e -> assertThat(sqlState(e)).isEqualTo("23514"));
        // another user's run, an unknown run, a run that is not RUNNING
        assertThatThrownBy(() -> runs.startStep(run, bob, W, 2, "readFile", Map.of())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> runs.startStep(UUID.randomUUID(), alice, W, 1, "readFile", Map.of()))
                .isInstanceOf(IllegalStateException.class);
        UUID queued = runs.insertQueued(alice, repo, "Review PR #3", 3, 2);
        assertThatThrownBy(() -> runs.startStep(queued, alice, W, 1, "readFile", Map.of())).isInstanceOf(IllegalStateException.class);
        UUID finished = runningRun(alice, repo, 2);
        assertThat(runs.finishOwned(finished, W, AgentRunStatus.COMPLETED, null, null, null)).isTrue();
        assertThatThrownBy(() -> runs.startStep(finished, alice, W, 1, "readFile", Map.of())).isInstanceOf(IllegalStateException.class);

        assertThat(stepCount(run)).isEqualTo(1);
        assertThat(stepsUsed(run)).isEqualTo(1);
        assertThat(stepCount(queued) + stepCount(finished)).isZero();
        assertThat(stepsUsed(queued) + stepsUsed(finished)).isZero();

        // completion is bound to the exact (step, run) pair and to a STARTED row
        assertThatThrownBy(() -> runs.completeStep(first, queued, W, AgentStepStatus.OK, 1, null, 1))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> runs.completeStep(999_999_999L, run, W, AgentStepStatus.OK, 1, null, 1))
                .isInstanceOf(IllegalStateException.class);
        runs.completeStep(first, run, W, AgentStepStatus.OK, 1, null, 1);
        assertThatThrownBy(() -> runs.completeStep(first, run, W, AgentStepStatus.ERROR, 1, AgentErrorCode.TOOL_FAILED, 1))
                .isInstanceOf(IllegalStateException.class);
        assertThat(stepRow(first).get("status")).isEqualTo("OK");
    }

    // ------------------------------------------------------------------ transaction boundaries

    @Test
    void startedStepSurvivesAnOuterRollback() {
        long alice = user();
        UUID run = runningRun(alice, repo(alice, "READY", BASE), 4);
        long marker = ids.incrementAndGet();
        AtomicLong stepId = new AtomicLong();
        TransactionTemplate outer = new TransactionTemplate(tm);
        assertThatThrownBy(() -> outer.executeWithoutResult(status -> {
            jdbc.update("INSERT INTO users (github_id, login) VALUES (?, 'outer-marker')", marker);
            stepId.set(runs.startStep(run, alice, W, 1, "readFile", Map.of("path", "src/A.java")));
            throw new IllegalStateException("simulated failure after the step was recorded");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE github_id = ?", Integer.class, marker))
                .isZero();                                                     // the outer work rolled back
        assertThat(stepRow(stepId.get()).get("status")).isEqualTo("STARTED"); // the REQUIRES_NEW write did not
        assertThat(stepsUsed(run)).isEqualTo(1);
    }

    @Test
    void toolStepIsCommittedBeforeTheExternalCallAndNoTransactionIsOpenDuringIt() {
        long alice = user();
        long repo = repo(alice, "READY", BASE);
        UUID run = runningRun(alice, repo, 4);
        AtomicReference<Map<String, Object>> seenDuringCall = new AtomicReference<>();
        AtomicReference<Boolean> txActive = new AtomicReference<>();
        AtomicReference<Integer> idleInTx = new AtomicReference<>();
        GitHubPrClient github = mock(GitHubPrClient.class);
        when(github.getFileAtCommit(anyLong(), anyString(), anyString(), anyString())).thenAnswer(inv -> {
            // read from a separate autocommit connection: only committed data is visible
            seenDuringCall.set(jdbc.queryForMap("SELECT id, status, output_chars, duration_ms FROM agent_steps WHERE run_id = ?", run));
            txActive.set(TransactionSynchronizationManager.isActualTransactionActive());
            idleInTx.set(jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND pid <> pg_backend_pid() AND state LIKE 'idle in transaction%'""",
                    Integer.class));
            return "class A {}\n";
        });

        String out = tools(alice, run, repo, 4, github).readFile("src/A.java", null, null);

        assertThat(parse(out).get("status").asString()).isEqualTo("OK");
        assertThat(seenDuringCall.get().get("status")).isEqualTo("STARTED");
        assertThat(seenDuringCall.get().get("output_chars")).isNull();
        assertThat(seenDuringCall.get().get("duration_ms")).isNull();
        assertThat(txActive.get()).isFalse();
        assertThat(idleInTx.get()).isZero();
        Map<String, Object> after = jdbc.queryForMap(
                "SELECT id, status, output_chars, duration_ms FROM agent_steps WHERE run_id = ?", run);
        assertThat(after.get("id")).isEqualTo(seenDuringCall.get().get("id"));   // same row
        assertThat(after.get("status")).isEqualTo("OK");
        assertThat(after.get("output_chars")).isEqualTo(out.length());
        assertThat(after.get("duration_ms")).isNotNull();
        assertThat(stepCount(run)).isEqualTo(1);
    }

    // ------------------------------------------------------------------ IndexedCodeSearch

    @Test
    void searchReturnsOnlyTheOwnersChunksAtTheBaseCommitInRankOrder() {
        long alice = user();
        long bob = user();
        long aliceRepo = repo(alice, "READY", BASE);
        long bobRepo = repo(bob, "READY", BASE);
        chunk(aliceRepo, BASE, "src/OwnerService.java", "OwnerService.validateOwner", 10, 40,
                "void validateOwner(Owner owner) { if (owner == null) throw new IllegalArgumentException(); validateOwner(owner); }");
        chunk(aliceRepo, BASE, "src/OwnerController.java", "OwnerController.create", 5, 25,
                "Owner create() { service.validateOwner(owner); }");
        chunk(aliceRepo, BASE, "src/PetController.java", "PetController.list", 1, 9, "List<Pet> list() { return pets; }");
        chunk(aliceRepo, OLD, "src/Stale.java", "Stale.validateOwner", 1, 5, "void validateOwner() {}");
        chunk(bobRepo, BASE, "src/BobOwner.java", "BobOwner.validateOwner", 1, 5, "void validateOwner() {}");

        String tsq = new KeywordQueryBuilder().build("validateOwner");
        List<IndexedCodeSearch.Location> hits = search.search(alice, aliceRepo, BASE, tsq, 10);
        assertThat(hits).extracting(IndexedCodeSearch.Location::path)
                .containsExactly("src/OwnerService.java", "src/OwnerController.java");   // higher rank first
        assertThat(hits.get(0)).isEqualTo(
                new IndexedCodeSearch.Location("src/OwnerService.java", 10, 40, "OwnerService.validateOwner"));

        assertThat(search.search(alice, aliceRepo, BASE, tsq, 1)).hasSize(1);                     // limit
        assertThat(search.search(bob, aliceRepo, BASE, tsq, 10)).isEmpty();                        // not the owner
        assertThat(search.search(alice, bobRepo, BASE, tsq, 10)).isEmpty();
        assertThat(search.search(alice, aliceRepo, OLD, tsq, 10)).isEmpty();   // repo is indexed at BASE, not OLD
        assertThat(search.search(bob, bobRepo, BASE, tsq, 10)).extracting(IndexedCodeSearch.Location::path)
                .containsExactly("src/BobOwner.java");
    }

    @Test
    void equalRankResultsAreOrderedByPathThenLineAndLimited() {
        long alice = user();
        long repo = repo(alice, "READY", BASE);
        for (String path : List.of("src/C.java", "src/A.java", "src/B.java")) {
            chunk(repo, BASE, path, "X.render", 30, 40, "void render() {}");
            chunk(repo, BASE, path, "X.render", 5, 15, "void render() {}");
        }
        List<IndexedCodeSearch.Location> hits = search.search(alice, repo, BASE, "render:*", 4);
        assertThat(hits).extracting(l -> l.path() + ":" + l.startLine())
                .containsExactly("src/A.java:5", "src/A.java:30", "src/B.java:5", "src/B.java:30");
    }

    @Test
    void staleIndexReturnsNothingEvenIfChunksMatch() {
        long alice = user();
        long repo = repo(alice, "READY", OLD);                 // indexed at an older commit
        chunk(repo, OLD, "src/A.java", "A.validateOwner", 1, 5, "void validateOwner() {}");
        chunk(repo, BASE, "src/B.java", "B.validateOwner", 1, 5, "void validateOwner() {}");   // not the indexed commit
        String tsq = new KeywordQueryBuilder().build("validateOwner");
        assertThat(search.search(alice, repo, BASE, tsq, 10)).isEmpty();
    }

    @Test
    void searchValuesAreBoundParameters() {
        assertThat(IndexedCodeSearch.class.getDeclaredFields()).anySatisfy(f -> assertThat(f.getName()).isEqualTo("SEARCH_SQL"));
        long alice = user();
        long repo = repo(alice, "READY", BASE);
        chunk(repo, BASE, "src/A.java", "A.run", 1, 5, "void run() {}");
        int before = jdbc.queryForObject("SELECT count(*) FROM code_chunks", Integer.class);
        // a hostile tsquery string is a bound value: at worst a tsquery syntax error, never executed SQL
        for (String hostile : List.of("x'); DROP TABLE code_chunks; --", "run:* ) ; DELETE FROM repos ; --")) {
            try {
                search.search(alice, repo, BASE, hostile, 10);
            } catch (RuntimeException e) {
                assertThat(sqlState(e)).isIn("42601", "22023", null);
            }
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM code_chunks", Integer.class)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM repos WHERE id = ?", Integer.class, repo)).isEqualTo(1);
    }

    // ------------------------------------------------------------------ searchCode through RepoTools (production checks)

    @Test
    void searchCodeEnforcesOwnershipReadinessAndBaseCommit() {
        long alice = user();
        long bob = user();
        long ready = repo(alice, "READY", BASE);
        long indexing = repo(alice, "INDEXING", BASE);
        long stale = repo(alice, "READY", OLD);
        long bobs = repo(bob, "READY", BASE);
        for (long r : new long[]{ready, indexing, stale, bobs}) {
            chunk(r, BASE, "src/Owner.java", "Owner.validateOwner", 3, 9, "void validateOwner() {}");
        }
        GitHubPrClient github = mock(GitHubPrClient.class);

        JsonNode ok = parse(tools(alice, runningRun(alice, ready, 4), ready, 4, github).searchCode("validateOwner"));
        assertThat(ok.get("status").asString()).isEqualTo("OK");
        assertThat(ok.get("content").asString()).isEqualTo("src/Owner.java:3-9 Owner.validateOwner\n");
        assertThat(ok.get("indexedCommit").asString()).isEqualTo(BASE);

        assertThat(parse(tools(alice, runningRun(alice, indexing, 4), indexing, 4, github).searchCode("validateOwner"))
                .get("error").asString()).isEqualTo("INDEX_NOT_READY");
        assertThat(parse(tools(alice, runningRun(alice, stale, 4), stale, 4, github).searchCode("validateOwner"))
                .get("error").asString()).isEqualTo("INDEX_NOT_AT_PR_BASE");
        // a context pointing at another user's repository: the run itself must be alice's, and the lookup is scoped
        UUID aliceRun = runningRun(alice, ready, 4);
        assertThat(parse(tools(alice, aliceRun, bobs, 4, github).searchCode("validateOwner")).get("error").asString())
                .isEqualTo("NOT_FOUND");

        // each call recorded one step whose input holds only the length and hash of the query
        Map<String, Object> step = jdbc.queryForMap("SELECT status, error_code, input::text AS input FROM agent_steps WHERE run_id = ?",
                aliceRun);
        assertThat(step.get("status")).isEqualTo("ERROR");
        assertThat(step.get("error_code")).isEqualTo("NOT_FOUND");
        assertThat((String) step.get("input")).doesNotContain("validateOwner");
        assertThat(json.readValue((String) step.get("input"), Map.class)).containsOnlyKeys("queryLength", "queryHash");
    }

    @Test
    void hostileSearchTextIsHarmlessEndToEnd() {
        long alice = user();
        long repo = repo(alice, "READY", BASE);
        chunk(repo, BASE, "src/A.java", "A.drop", 1, 5, "void drop() {}");
        int before = jdbc.queryForObject("SELECT count(*) FROM code_chunks", Integer.class);
        JsonNode out = parse(tools(alice, runningRun(alice, repo, 4), repo, 4, mock(GitHubPrClient.class))
                .searchCode("x'); DROP TABLE code_chunks; --"));
        assertThat(out.get("status").asString()).isEqualTo("OK");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM code_chunks", Integer.class)).isEqualTo(before);
        assertThat(Optional.ofNullable(out.get("content")).map(JsonNode::asString).orElse("")).contains("src/A.java");
    }

    // ------------------------------------------------------------------ V6: worker leases and recovery

    private void expireLease(UUID run) {
        jdbc.update("UPDATE agent_runs SET lease_expires_at = now() - interval '1 second' WHERE id = ?", run);
    }

    private Map<String, Object> runRow(UUID run) {
        return jdbc.queryForMap("SELECT status, worker_id, lease_expires_at, error_code FROM agent_runs WHERE id = ?", run);
    }

    @Test
    void competingWorkersCannotBothClaimARun() throws Exception {
        long alice = user();
        long repo = repo(alice, "READY", BASE);
        for (int round = 0; round < 5; round++) {
            UUID run = runs.insertQueued(alice, repo, "Review PR #3", 3, 4);
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(8);
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            List<java.util.concurrent.Future<Boolean>> results = new java.util.ArrayList<>();
            for (int i = 0; i < 8; i++) {
                String worker = "competitor-" + i;
                results.add(pool.submit(() -> {
                    go.await();
                    return runs.claimQueued(run, worker, LEASE, "m");
                }));
            }
            go.countDown();
            int winners = 0;
            for (java.util.concurrent.Future<Boolean> r : results) {
                winners += r.get(30, java.util.concurrent.TimeUnit.SECONDS) ? 1 : 0;
            }
            pool.shutdownNow();
            assertThat(winners).isEqualTo(1);
            assertThat((String) runRow(run).get("worker_id")).startsWith("competitor-");
        }
    }

    @Test
    void leaseRenewalExtendsOnlyTheOwnersLeaseUsingTheDatabaseClock() {
        long alice = user();
        UUID run = runs.insertQueued(alice, repo(alice, "READY", BASE), "Review PR #3", 3, 4);
        assertThat(runs.claimQueued(run, W, java.time.Duration.ofSeconds(2), "m")).isTrue();
        java.sql.Timestamp first = (java.sql.Timestamp) runRow(run).get("lease_expires_at");
        assertThat(runs.renewLease(run, W, java.time.Duration.ofMinutes(10))).isTrue();
        java.sql.Timestamp renewed = (java.sql.Timestamp) runRow(run).get("lease_expires_at");
        assertThat(renewed).isAfter(first);
        assertThat(jdbc.queryForObject("SELECT lease_expires_at > now() + interval '9 minutes' FROM agent_runs WHERE id = ?",
                Boolean.class, run)).isTrue();
        assertThat(runs.renewLease(run, W2, LEASE)).isFalse();
        assertThat(runRow(run).get("lease_expires_at")).isEqualTo(renewed);
    }

    @Test
    void expiredLeaseIsRecoveredAndTheCrashedWorkerCanNoLongerWrite() {
        long alice = user();
        long repo = repo(alice, "READY", BASE);
        UUID crashed = runningRun(alice, repo, 4);
        long started = runs.startStep(crashed, alice, W, 1, "readFile", Map.of("path", "src/A.java"));
        long done = runs.startStep(crashed, alice, W, 2, "readFile", Map.of());
        runs.completeStep(done, crashed, W, AgentStepStatus.OK, 10, null, 5);
        UUID live = runs.insertQueued(alice, repo, "Review PR #3", 3, 4);
        assertThat(runs.claimQueued(live, W2, LEASE, "m")).isTrue();

        assertThat(runs.recoverExpired(W2, 20)).doesNotContain(crashed, live);   // nothing expired yet
        expireLease(crashed);
        assertThat(runs.recoverExpired(W2, 20)).contains(crashed).doesNotContain(live);

        Map<String, Object> row = runRow(crashed);
        assertThat(row.get("status")).isEqualTo("FAILED");
        assertThat(row.get("error_code")).isEqualTo("WORKER_LOST");
        assertThat(row.get("worker_id")).isEqualTo(W2);                  // who recovered it
        assertThat(stepRow(started).get("status")).isEqualTo("INTERRUPTED");
        assertThat(stepRow(done).get("status")).isEqualTo("OK");          // finished steps are kept as they were
        assertThat(runRow(live).get("status")).isEqualTo("RUNNING");       // a live lease is never taken

        // the crashed ("zombie") worker wakes up: every write it attempts is refused
        assertThat(runs.renewLease(crashed, W, LEASE)).isFalse();
        assertThatThrownBy(() -> runs.startStep(crashed, alice, W, 3, "readFile", Map.of()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> runs.completeStep(started, crashed, W, AgentStepStatus.OK, 1, null, 1))
                .isInstanceOf(IllegalStateException.class);
        assertThat(runs.finishOwned(crashed, W, AgentRunStatus.COMPLETED, 1, report(), null)).isFalse();
        assertThat(runRow(crashed).get("status")).isEqualTo("FAILED");
        assertThat(runs.recoverExpired(W2, 20)).doesNotContain(crashed);   // recovered exactly once
    }

    @Test
    void concurrentRecoverersNeverProcessTheSameRunTwice() throws Exception {
        long alice = user();
        long repo = repo(alice, "READY", BASE);
        List<UUID> expired = new java.util.ArrayList<>();
        for (int i = 0; i < 12; i++) {
            UUID run = runningRun(alice, repo, 4);
            expireLease(run);
            expired.add(run);
        }
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        List<java.util.concurrent.Future<List<UUID>>> results = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String worker = "recoverer-" + i;
            results.add(pool.submit(() -> {
                go.await();
                return runs.recoverExpired(worker, 5);
            }));
        }
        go.countDown();
        List<UUID> all = new java.util.ArrayList<>();
        for (java.util.concurrent.Future<List<UUID>> r : results) {
            all.addAll(r.get(30, java.util.concurrent.TimeUnit.SECONDS));
        }
        pool.shutdownNow();
        List<UUID> ours = all.stream().filter(expired::contains).toList();
        assertThat(ours).doesNotHaveDuplicates();
        all.addAll(runs.recoverExpired("recoverer-final", 50));
        assertThat(all).containsAll(expired);
        for (UUID run : expired) {
            assertThat(runRow(run).get("status")).isEqualTo("FAILED");
        }
    }

    @Test
    void v6RefusesARunningRunWithoutOwnerOrLease() {
        long alice = user();
        UUID run = runs.insertQueued(alice, repo(alice, "READY", BASE), "Review PR #3", 3, 4);
        assertThatThrownBy(() -> jdbc.update("UPDATE agent_runs SET status = 'RUNNING' WHERE id = ?", run))
                .satisfies(e -> assertThat(sqlState(e)).isEqualTo("23514"));
        assertThatThrownBy(() -> jdbc.update("UPDATE agent_runs SET status = 'RUNNING', worker_id = 'w' WHERE id = ?", run))
                .satisfies(e -> assertThat(sqlState(e)).isEqualTo("23514"));
        assertThatThrownBy(() -> jdbc.update("UPDATE agent_runs SET worker_id = '  ' WHERE id = ?", run))
                .satisfies(e -> assertThat(sqlState(e)).isEqualTo("23514"));
        assertThat(jdbc.queryForList("SELECT indexname FROM pg_indexes WHERE tablename = 'agent_runs'", String.class))
                .contains("idx_agent_runs_running_lease", "idx_agent_runs_queued_created");
    }

    @Test
    void strandedQueuedRunsAreFoundForAnyWorkerAndTimeOutLater() {
        long alice = user();
        UUID run = runs.insertQueued(alice, repo(alice, "READY", BASE), "Review PR #3", 3, 4);
        assertThat(runs.findQueuedOlderThan(java.time.Duration.ofMinutes(5), 100)).doesNotContain(run);
        jdbc.update("UPDATE agent_runs SET created_at = now() - interval '10 minutes' WHERE id = ?", run);
        assertThat(runs.findQueuedOlderThan(java.time.Duration.ofMinutes(5), 100)).contains(run);
        runs.expireQueued(java.time.Duration.ofMinutes(30));
        assertThat(runRow(run).get("status")).isEqualTo("QUEUED");
        jdbc.update("UPDATE agent_runs SET created_at = now() - interval '31 minutes' WHERE id = ?", run);
        assertThat(runs.expireQueued(java.time.Duration.ofMinutes(30))).isGreaterThanOrEqualTo(1);
        assertThat(runRow(run).get("status")).isEqualTo("FAILED");
        assertThat(runRow(run).get("error_code")).isEqualTo("QUEUE_TIMEOUT");
        assertThat(runs.claimQueued(run, W, LEASE, "m")).isFalse();
    }

    @Test
    void workerClaimsReviewsAndFinishesWithTheRealDatabase() throws Exception {
        long alice = user();
        long repo = repo(alice, "READY", BASE);
        AgentReviewer reviewer = mock(AgentReviewer.class);
        java.util.concurrent.atomic.AtomicReference<String> leaseDuringReview = new java.util.concurrent.atomic.AtomicReference<>();
        when(reviewer.review(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> {
            AgentRunRepository.RunRow row = inv.getArgument(0);
            leaseDuringReview.set(jdbc.queryForObject("SELECT status || '/' || worker_id FROM agent_runs WHERE id = ?",
                    String.class, row.id()));
            Thread.sleep(700);   // long enough for a few lease renewals
            return new AgentReviewer.Outcome(AgentRunStatus.COMPLETED, 321, report(), null, false);
        });
        AgentWorkerProperties wp = new AgentWorkerProperties(1, 2, java.time.Duration.ofSeconds(3),
                java.time.Duration.ofMillis(200), java.time.Duration.ofHours(1), java.time.Duration.ofMinutes(5),
                java.time.Duration.ofMinutes(30), java.time.Duration.ofSeconds(5));
        AgentWorker worker = new AgentWorker(runs, reviewer, wp, "it-worker-e2e");
        worker.start();
        try {
            UUID run = runs.insertQueued(alice, repo, "Review PR #3", 3, 4);
            java.sql.Timestamp before = jdbc.queryForObject("SELECT now()", java.sql.Timestamp.class);
            worker.submit(run);
            long deadline = System.currentTimeMillis() + 20_000;
            while (!"COMPLETED".equals(runRow(run).get("status")) && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            Map<String, Object> row = runRow(run);
            assertThat(row.get("status")).isEqualTo("COMPLETED");
            assertThat(row.get("worker_id")).isEqualTo("it-worker-e2e");
            assertThat(row.get("lease_expires_at")).isNull();
            assertThat(leaseDuringReview.get()).isEqualTo("RUNNING/it-worker-e2e");
            AgentRunRepository.RunRow done = runs.findRun(run, alice).orElseThrow();
            assertThat(done.totalTokens()).isEqualTo(321);
            assertThat(json.readValue(done.resultJson(), ReviewReport.class)).isEqualTo(report());
            assertThat(done.startedAt()).isAfterOrEqualTo(before.toInstant().minusSeconds(1));
        } finally {
            worker.stop();
        }
    }

    @Test
    void queueRejectionLeavesNoClaimAndTheServicePersistsAgentBusy() throws Exception {
        long alice = user();
        long repo = repo(alice, "READY", BASE);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        AgentReviewer reviewer = mock(AgentReviewer.class);
        when(reviewer.review(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> {
            release.await(20, java.util.concurrent.TimeUnit.SECONDS);
            return new AgentReviewer.Outcome(AgentRunStatus.COMPLETED, 1, null, null, false);
        });
        AgentWorkerProperties wp = new AgentWorkerProperties(1, 0, java.time.Duration.ofSeconds(30),
                java.time.Duration.ofSeconds(10), java.time.Duration.ofHours(1), java.time.Duration.ofMinutes(5),
                java.time.Duration.ofMinutes(30), java.time.Duration.ofSeconds(5));
        AgentWorker worker = new AgentWorker(runs, reviewer, wp, "it-worker-busy");
        worker.start();
        try {
            AgentRunService service = new AgentRunService(runs, AgentProperties.defaults(), worker);
            AgentRunRepository.RunRow first = service.start(alice, repo, "Review PR #3", null, null);
            long deadline = System.currentTimeMillis() + 10_000;
            while (!"RUNNING".equals(runRow(first.id()).get("status")) && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertThatThrownBy(() -> service.start(alice, repo, "Review PR #4", null, null))
                    .isInstanceOfSatisfying(in.CodeSentinel.CodeSentinel_AI.common.ApiException.class,
                            e -> assertThat(e.getCode()).isEqualTo("AGENT_BUSY"));
            Map<String, Object> busy = jdbc.queryForMap(
                    "SELECT status, error_code, worker_id, lease_expires_at FROM agent_runs WHERE user_id = ? AND pr_number = 4", alice);
            assertThat(busy.get("status")).isEqualTo("FAILED");
            assertThat(busy.get("error_code")).isEqualTo("AGENT_BUSY");
            assertThat(busy.get("worker_id")).isNull();          // never claimed
            assertThat(busy.get("lease_expires_at")).isNull();
        } finally {
            release.countDown();
            worker.stop();
        }
    }

    // ------------------------------------------------------------------ lease fencing (expired, not yet recovered)

    @Test
    void expiredWorkerIsFencedBeforeRecoveryRuns() {
        long alice = user();
        UUID run = runningRun(alice, repo(alice, "READY", BASE), 4);
        long open = runs.startStep(run, alice, W, 1, "readFile", Map.of("path", "src/A.java"));
        expireLease(run);                                    // the lease ran out; no recovery pass has happened yet
        Map<String, Object> before = runRow(run);

        assertThat(runs.renewLease(run, W, LEASE)).as("renew an expired lease").isFalse();
        assertThat(runs.findRunForWorker(run, W)).as("load an expired run for work").isEmpty();
        assertThatThrownBy(() -> runs.startStep(run, alice, W, 2, "readFile", Map.of())).as("start a step")
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> runs.completeStep(open, run, W, AgentStepStatus.OK, 1, null, 1)).as("complete a step")
                .isInstanceOf(IllegalStateException.class);
        assertThat(runs.finishOwned(run, W, AgentRunStatus.COMPLETED, 1, report(), null)).as("finish the run").isFalse();

        // nothing the stale worker attempted was written
        assertThat(runRow(run)).isEqualTo(before);
        assertThat(stepsUsed(run)).isEqualTo(1);
        assertThat(stepCount(run)).isEqualTo(1);
        assertThat(stepRow(open).get("status")).isEqualTo("STARTED");
        assertThat(runs.findRun(run, alice).orElseThrow().resultJson()).isNull();

        // recovery then finalizes it exactly once
        assertThat(runs.recoverExpired(W2, 50)).contains(run);
        assertThat(runRow(run).get("status")).isEqualTo("FAILED");
        assertThat(stepRow(open).get("status")).isEqualTo("INTERRUPTED");
    }

    @Test
    void aValidLeaseStillWorksUpToItsExpiry() {
        long alice = user();
        UUID run = runningRun(alice, repo(alice, "READY", BASE), 4);
        jdbc.update("UPDATE agent_runs SET lease_expires_at = now() + interval '30 seconds' WHERE id = ?", run);
        long step = runs.startStep(run, alice, W, 1, "readFile", Map.of());
        runs.completeStep(step, run, W, AgentStepStatus.OK, 1, null, 1);
        assertThat(runs.renewLease(run, W, LEASE)).isTrue();
        assertThat(runs.findRunForWorker(run, W)).isPresent();
        assertThat(runs.finishOwned(run, W, AgentRunStatus.COMPLETED, 1, null, null)).isTrue();
    }

    @Test
    void renewalAndRecoveryRacingOnAnExpiredLeaseAlwaysEndInRecovery() throws Exception {
        long alice = user();
        long repo = repo(alice, "READY", BASE);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 25; round++) {
                UUID run = runningRun(alice, repo, 4);
                long open = runs.startStep(run, alice, W, 1, "readFile", Map.of());
                expireLease(run);
                java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
                var renew = pool.submit(() -> {
                    go.await();
                    return runs.renewLease(run, W, LEASE);
                });
                var recover = pool.submit(() -> {
                    go.await();
                    return runs.recoverExpired(W2, 50);
                });
                go.countDown();
                assertThat(renew.get(30, java.util.concurrent.TimeUnit.SECONDS)).as("round " + round).isFalse();
                List<UUID> recovered = new java.util.ArrayList<>(recover.get(30, java.util.concurrent.TimeUnit.SECONDS));
                if (!recovered.contains(run)) {
                    recovered.addAll(runs.recoverExpired(W2, 50));   // skipped only if another tx held the row
                }
                assertThat(recovered).as("round " + round).contains(run);
                assertThat(runRow(run).get("status")).isEqualTo("FAILED");
                assertThat(runRow(run).get("worker_id")).isEqualTo(W2);
                assertThat(stepRow(open).get("status")).isEqualTo("INTERRUPTED");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void renewalAndRecoveryRacingOnALiveLeaseNeverTakeTheRun() throws Exception {
        long alice = user();
        long repo = repo(alice, "READY", BASE);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 25; round++) {
                UUID run = runningRun(alice, repo, 4);
                java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
                var renew = pool.submit(() -> {
                    go.await();
                    return runs.renewLease(run, W, LEASE);
                });
                var recover = pool.submit(() -> {
                    go.await();
                    return runs.recoverExpired(W2, 50);
                });
                go.countDown();
                assertThat(renew.get(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(recover.get(30, java.util.concurrent.TimeUnit.SECONDS)).doesNotContain(run);
                assertThat(runRow(run).get("status")).isEqualTo("RUNNING");
                assertThat(runRow(run).get("worker_id")).isEqualTo(W);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aWriteBlockedBehindRecoveryIsRefusedOnceRecoveryCommits() throws Exception {
        long alice = user();
        UUID run = runningRun(alice, repo(alice, "READY", BASE), 4);
        long open = runs.startStep(run, alice, W, 1, "readFile", Map.of());
        expireLease(run);
        // hold the run row locked in a separate transaction, as a recovering instance does, then release it as FAILED
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try (var ps = c.prepareStatement("SELECT id FROM agent_runs WHERE id = ? FOR UPDATE")) {
                ps.setObject(1, run);
                ps.executeQuery().close();
            }
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                var finish = pool.submit(() -> runs.finishOwned(run, W, AgentRunStatus.COMPLETED, 1, report(), null));
                Thread.sleep(300);                                // the stale finish is now waiting for the row lock
                try (var ps = c.prepareStatement("UPDATE agent_runs SET status = 'FAILED', error_code = 'WORKER_LOST',"
                        + " finished_at = now(), worker_id = ?, lease_expires_at = NULL WHERE id = ?")) {
                    ps.setString(1, W2);
                    ps.setObject(2, run);
                    ps.executeUpdate();
                }
                c.commit();
                assertThat(finish.get(30, java.util.concurrent.TimeUnit.SECONDS)).isFalse();
            } finally {
                pool.shutdownNow();
            }
        }
        assertThat(runRow(run).get("status")).isEqualTo("FAILED");
        assertThat(runs.findRun(run, alice).orElseThrow().resultJson()).isNull();
        assertThat(stepRow(open).get("status")).isEqualTo("STARTED");   // untouched by the refused writer
    }
}