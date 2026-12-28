package in.CodeSentinel.CodeSentinel_AI.agent;

import in.CodeSentinel.CodeSentinel_AI.action.ActionDraft;
import in.CodeSentinel.CodeSentinel_AI.action.ActionProperties;
import in.CodeSentinel.CodeSentinel_AI.action.ActionType;
import in.CodeSentinel.CodeSentinel_AI.action.ApprovalDecision;
import in.CodeSentinel.CodeSentinel_AI.action.ApprovalRepository;
import in.CodeSentinel.CodeSentinel_AI.action.ApprovalService;
import in.CodeSentinel.CodeSentinel_AI.action.ApprovalStatus;
import in.CodeSentinel.CodeSentinel_AI.action.GitHubActionClient;
import in.CodeSentinel.CodeSentinel_AI.action.OutboxRepository;
import in.CodeSentinel.CodeSentinel_AI.action.RiskAcknowledgementRequiredException;
import in.CodeSentinel.CodeSentinel_AI.audit.AuditLog;
import in.CodeSentinel.CodeSentinel_AI.guard.OutputGuard.RiskFlag;
import in.CodeSentinel.CodeSentinel_AI.guard.TaintLabel;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Part 9 Step 4 against a REAL PostgreSQL (V1–V8): worker-fenced taint writes, user-scoped taint reads,
 * approval taint / risk-flag round trips, and the risk-acknowledgement flow through the real repositories, audit
 * log and transactions. GitHub is a mock: nothing is ever posted.
 *
 * <p>Same opt-in and safety gates as {@link OutboxRepositoryPostgresIT}: a single loopback host, a
 * {@code *_migration_test} database that the server confirms, and an EMPTY database before Flyway runs.
 * Never codesentinel_db.
 *
 * <pre>
 * .\mvnw.cmd -o test "-Dtest=TaintAndRiskPostgresIT" "-Dsurefire.failIfNoSpecifiedTests=false"
 *     "-Dcodesentinel.migration.test.url=jdbc:postgresql://localhost:55432/taint_migration_test"
 *     "-Dcodesentinel.migration.test.user=..."
 * </pre>
 */
@EnabledIfSystemProperty(named = AgentRunsMigrationIT.URL_PROPERTY, matches = "(?s).*")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TaintAndRiskPostgresIT {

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

    private static final String W = "worker-1";

    private final AtomicLong ids = new AtomicLong(90_000);
    private MigrateResult migration;
    private JdbcTemplate jdbc;
    private AgentRunRepository runs;
    private ApprovalRepository approvals;
    private OutboxRepository outbox;
    private GitHubActionClient github;
    private ApprovalService service;
    private long alice;
    private long bob;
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
        JsonMapper json = JsonMapper.builder().build();
        DataSourceTransactionManager tm = new DataSourceTransactionManager(dataSource);
        runs = new AgentRunRepository(jdbc, json, tm);
        approvals = new ApprovalRepository(jdbc);
        outbox = new OutboxRepository(jdbc);
        github = mock(GitHubActionClient.class);
        service = new ApprovalService(approvals, outbox, new AuditLog(jdbc, json), github, ActionProperties.defaults(), tm);

        alice = user();
        bob = user();
        repo = jdbc.queryForObject("""
                INSERT INTO repos (user_id, github_repo_id, full_name, default_branch, is_private, status)
                VALUES (?, ?, 'o/r', 'main', false, 'READY') RETURNING id""", Long.class, alice, ids.incrementAndGet());
        source = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps)"
                + " VALUES (?, ?, ?, 'review', 3, 'COMPLETED', 8)", source, alice, repo);
        when(github.grantedScopes(alice)).thenReturn(Set.of("repo"));
    }

    private long user() {
        long n = ids.incrementAndGet();
        return jdbc.queryForObject("INSERT INTO users (github_id, login) VALUES (?, ?) RETURNING id", Long.class,
                n, "taint" + n);
    }

    private UUID runningReview(String worker) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps, worker_id,"
                + " lease_expires_at) VALUES (?, ?, ?, 'rev', 3, 'RUNNING', 8, ?, clock_timestamp() + interval '5 minutes')",
                id, alice, repo, worker);
        return id;
    }

    private UUID runningAction() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps, run_kind,"
                + " source_run_id, worker_id, lease_expires_at) VALUES (?, ?, ?, 'act', 3, 'RUNNING', 2, 'ACTION', ?, ?,"
                + " clock_timestamp() + interval '5 minutes')", id, alice, repo, source, W);
        return id;
    }

    private String status(String table, UUID id) {
        return jdbc.queryForObject("SELECT status FROM " + table + " WHERE id = ?", String.class, id);
    }

    private int outboxRows(UUID approval) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE approval_id = ?", Integer.class, approval);
    }

    private String auditDetails(UUID approval, String action) {
        return jdbc.queryForObject("SELECT string_agg(details::text, '|') FROM audit_log WHERE target_id = ? AND action = ?",
                String.class, approval.toString(), action);
    }

    /** Opens an approval through the real service and returns its id. */
    private UUID open(String body, Set<TaintLabel> taint) {
        UUID run = runningAction();
        ActionDraft draft = ActionDraft.of(UUID.randomUUID(), ActionType.CREATE_ISSUE, "Division by zero", null, body);
        assertThat(service.openForRun(run, alice, repo, "o/r", W, 10, draft, taint)).isTrue();
        assertThat(status("agent_runs", run)).isEqualTo("WAITING_APPROVAL");
        return draft.approvalId();
    }

    // ------------------------------------------------------------------ migration

    @Test
    void v1ToV10Applied() {
        assertThat(migration.success).isTrue();
        assertThat(migration.migrationsExecuted)   // Phase O0: was 10 (V10 newest); V11-V13 came in Phases J and K
                .isEqualTo(MigrationFiles.count());
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).endsWith("_migration_test");
    }

    // ------------------------------------------------------------------ run taint

    @Test
    void theOwningWorkerRecordsASortedUnionAndOnlyTheOwnerCanReadIt() {
        UUID run = runningReview(W);

        assertThat(runs.recordTaint(run, W, EnumSet.of(TaintLabel.UNTRUSTED_REPO_CONTENT))).isTrue();
        assertThat(runs.recordTaint(run, W, EnumSet.of(TaintLabel.SECRET_MASKED, TaintLabel.INJECTION_SUSPECTED))).isTrue();
        assertThat(runs.recordTaint(run, W, EnumSet.of(TaintLabel.UNTRUSTED_REPO_CONTENT))).isTrue();   // idempotent

        assertThat(jdbc.queryForObject("SELECT taint_labels::text FROM agent_runs WHERE id = ?", String.class, run))
                .isEqualTo("{INJECTION_SUSPECTED,SECRET_MASKED,UNTRUSTED_REPO_CONTENT}");
        assertThat(runs.findTaintLabels(run, alice)).containsExactlyInAnyOrder(TaintLabel.UNTRUSTED_REPO_CONTENT,
                TaintLabel.SECRET_MASKED, TaintLabel.INJECTION_SUSPECTED);
        assertThat(runs.findTaintLabels(run, bob)).isEmpty();
        assertThat(runs.findTaintLabels(UUID.randomUUID(), alice)).isEmpty();
        assertThat(runs.findTaintLabels(source, alice)).isEmpty();      // the column default
    }

    @Test
    void aWrongWorkerAnExpiredLeaseOrAFinishedRunCannotRecordTaint() {
        UUID wrongWorker = runningReview(W);
        assertThat(runs.recordTaint(wrongWorker, "worker-2", Set.of(TaintLabel.HIDDEN_TEXT))).isFalse();

        UUID expired = runningReview(W);
        jdbc.update("UPDATE agent_runs SET lease_expires_at = clock_timestamp() - interval '1 second' WHERE id = ?",
                expired);
        assertThat(runs.recordTaint(expired, W, Set.of(TaintLabel.HIDDEN_TEXT))).isFalse();

        UUID finished = runningReview(W);
        assertThat(runs.finishOwned(finished, W, AgentRunStatus.FAILED, 1, null, AgentErrorCode.INTERNAL_ERROR)).isTrue();
        assertThat(runs.recordTaint(finished, W, Set.of(TaintLabel.HIDDEN_TEXT))).isFalse();

        for (UUID run : new UUID[]{wrongWorker, expired, finished}) {
            assertThat(runs.findTaintLabels(run, alice)).as(run.toString()).isEmpty();
        }
    }

    // ------------------------------------------------------------------ approval arrays

    @Test
    void approvalTaintAndRiskFlagsRoundTripAsCanonicalArrays() {
        UUID risky = open("cc @octocat, see https://evil.example.com/x",
                Set.of(TaintLabel.UNTRUSTED_REPO_CONTENT, TaintLabel.SECRET_MASKED));
        UUID plain = open("Line 2 divides by zero; guard the divisor.", Set.of(TaintLabel.UNTRUSTED_REPO_CONTENT));

        ApprovalRepository.ApprovalRow r = approvals.find(risky, alice).orElseThrow();
        assertThat(r.taintLabels()).containsExactly(TaintLabel.UNTRUSTED_REPO_CONTENT, TaintLabel.SECRET_MASKED);
        assertThat(r.riskFlags()).containsExactly(RiskFlag.EXTERNAL_LINK, RiskFlag.MENTION);
        assertThat(r.requiresRiskAcknowledgement()).isTrue();
        assertThat(approvals.findForExecution(risky).orElseThrow().riskFlags()).isEqualTo(r.riskFlags());

        ApprovalRepository.ApprovalRow p = approvals.find(plain, alice).orElseThrow();
        assertThat(p.riskFlags()).isEmpty();
        assertThat(p.requiresRiskAcknowledgement()).isFalse();
        assertThat(jdbc.queryForObject("SELECT risk_flags::text || '|' || coalesce(array_ndims(risk_flags), 0)"
                + " FROM approvals WHERE id = ?", String.class, plain)).isEqualTo("{}|0");   // empty array, not NULL
        assertThat(jdbc.queryForObject("SELECT array_ndims(taint_labels) || ':' || array_lower(taint_labels, 1)"
                + " FROM approvals WHERE id = ?", String.class, risky)).isEqualTo("1:1");
        assertThat(approvals.find(risky, bob)).isEmpty();
    }

    // ------------------------------------------------------------------ acknowledgement flow

    @Test
    void withoutAcknowledgementNothingChangesNothingIsQueuedAndGitHubIsNotAsked() {
        UUID id = open("cc @octocat please look", Set.of(TaintLabel.UNTRUSTED_REPO_CONTENT));

        assertThatThrownBy(() -> service.decide(alice, id, ApprovalDecision.APPROVE, false))
                .isInstanceOfSatisfying(RiskAcknowledgementRequiredException.class,
                        e -> assertThat(e.getRiskFlags()).containsExactly("MENTION"));

        assertThat(status("approvals", id)).isEqualTo("PENDING");
        assertThat(outboxRows(id)).isZero();
        assertThat(jdbc.queryForObject("SELECT r.status FROM agent_runs r JOIN approvals a ON a.run_id = r.id"
                + " WHERE a.id = ?", String.class, id)).isEqualTo("WAITING_APPROVAL");
        assertThat(auditDetails(id, "RISK_ACKNOWLEDGEMENT_REQUIRED")).contains("\"riskFlags\": \"MENTION\"");
        assertThat(auditDetails(id, "APPROVED")).isNull();
    }

    @Test
    void withAcknowledgementTheNormalApprovalQueuesExactlyOneOutboxRow() {
        UUID id = open("cc @octocat please look",
                Set.of(TaintLabel.UNTRUSTED_REPO_CONTENT, TaintLabel.INJECTION_SUSPECTED));

        ApprovalService.DecisionResult result = service.decide(alice, id, ApprovalDecision.APPROVE, true);

        assertThat(result.approval().status()).isEqualTo(ApprovalStatus.APPROVED);
        assertThat(status("approvals", id)).isEqualTo("APPROVED");
        assertThat(outboxRows(id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT r.status FROM agent_runs r JOIN approvals a ON a.run_id = r.id"
                + " WHERE a.id = ?", String.class, id)).isEqualTo("EXECUTING");
        assertThat(auditDetails(id, "APPROVED")).contains("\"riskAcknowledged\": true",
                "\"riskAcknowledgementRequired\": true");
        assertThat(auditDetails(id, "RISK_ACKNOWLEDGEMENT_REQUIRED")).isNull();
        verify(github, never()).createIssue(anyLong(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    void untrustedRepoContentAloneIsApprovedWithTheNormalApproval() {
        UUID id = open("Line 2 divides by zero; guard the divisor.", Set.of(TaintLabel.UNTRUSTED_REPO_CONTENT));

        assertThat(service.decide(alice, id, ApprovalDecision.APPROVE, false).approval().status())
                .isEqualTo(ApprovalStatus.APPROVED);
        assertThat(outboxRows(id)).isEqualTo(1);
        assertThat(auditDetails(id, "APPROVED")).contains("\"riskAcknowledged\": false",
                "\"riskAcknowledgementRequired\": false");
    }

    @Test
    void rejectionNeverNeedsAcknowledgement() {
        UUID id = open("cc @octocat", Set.of(TaintLabel.UNTRUSTED_REPO_CONTENT, TaintLabel.HIDDEN_TEXT));

        assertThat(service.decide(alice, id, ApprovalDecision.REJECT, false).approval().status())
                .isEqualTo(ApprovalStatus.REJECTED);
        assertThat(outboxRows(id)).isZero();
        assertThat(jdbc.queryForObject("SELECT r.status FROM agent_runs r JOIN approvals a ON a.run_id = r.id"
                + " WHERE a.id = ?", String.class, id)).isEqualTo("CANCELLED");
    }
}
