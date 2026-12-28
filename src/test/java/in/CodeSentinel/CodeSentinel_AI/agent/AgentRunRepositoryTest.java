package in.CodeSentinel.CodeSentinel_AI.agent;

import in.CodeSentinel.CodeSentinel_AI.agent.review.ReviewReport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Steps 4 and 8: SQL, parameters, row-count checks and transaction boundaries with a mocked JdbcTemplate (no database). */
class AgentRunRepositoryTest {

    private static final UUID RUN = UUID.fromString("00000000-0000-0000-0000-000000000042");
    private static final String W = "host:1:abcd1234";
    private JdbcTemplate jdbc;
    private PlatformTransactionManager tm;
    private AgentRunRepository repo;
    private final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        repo = new AgentRunRepository(jdbc, json, tm);
    }

    private TransactionDefinition lastTransaction() {
        ArgumentCaptor<TransactionDefinition> def = ArgumentCaptor.forClass(TransactionDefinition.class);
        verify(tm, atLeastOnce()).getTransaction(def.capture());
        return def.getValue();
    }

    private String updateSql() {
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc, atLeastOnce()).update(sql.capture(), any(Object[].class));
        return sql.getValue();
    }

    /** The last update's SQL with every whitespace run collapsed to one space, so layout changes don't matter. */
    private String normalizedUpdateSql() {
        return updateSql().replaceAll("\\s+", " ").strip();
    }

    // ------------------------------------------------------------------ repositories and runs

    @Test
    @SuppressWarnings("unchecked")
    void ownedRepoLookupFiltersByRepoAndUser() {
        when(jdbc.query(anyString(), any(RowMapper.class), any(), any())).thenReturn(List.of());
        assertThat(repo.findOwnedRepo(7L, 2L)).isEmpty();
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(), any(RowMapper.class), eq(2L), eq(7L));
        assertThat(sql.getValue()).isEqualTo(
                // Phase K: a DISCONNECTED repository is not found for agent runs
                "SELECT id, full_name, status, last_indexed_sha FROM repos WHERE id = ? AND user_id = ? AND status <> 'DISCONNECTED'");
    }

    @Test
    void queuedRunIsInsertedWithItsParametersInItsOwnTransaction() {
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        UUID id = repo.insertQueued(7L, 2L, "Review PR #3", 3, 8);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(anyString(), args.capture());
        assertThat(updateSql()).contains("INSERT INTO agent_runs", "'QUEUED'");
        assertThat(args.getValue()).containsExactly(id, 7L, 2L, "Review PR #3", 3, 8);
        assertThat(lastTransaction().getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Test
    void invalidRunArgumentsAreRefusedBeforeSql() {
        assertThatThrownBy(() -> repo.insertQueued(7L, 2L, " ", 3, 8)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.insertQueued(7L, 2L, "g".repeat(501), 3, 8)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.insertQueued(7L, 2L, "g", 0, 8)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.insertQueued(7L, 2L, "g", 3, 16)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.claimQueued(RUN, " ", Duration.ofSeconds(1), "m")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.claimQueued(RUN, W, Duration.ZERO, "m")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.renewLease(RUN, "x".repeat(101), Duration.ofSeconds(1))).isInstanceOf(IllegalArgumentException.class);
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    // ------------------------------------------------------------------ worker ownership

    @Test
    void claimIsOneConditionalUpdateThatSetsOwnerLeaseAndModel() {
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        assertThat(repo.claimQueued(RUN, W, Duration.ofSeconds(90), "gpt-5.4-mini")).isTrue();
        verify(jdbc).update(anyString(), eq(W), eq(90.0), eq("gpt-5.4-mini"), eq(RUN));
        assertThat(updateSql()).contains("status = 'RUNNING'", "worker_id = ?", "now() + make_interval(secs => ?)",
                "WHERE id = ? AND status = 'QUEUED'");
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(0);
        assertThat(repo.claimQueued(RUN, W, Duration.ofSeconds(90), "m")).isFalse();   // someone else won
    }

    @Test
    void renewAndFinishAreConditionalOnTheOwningWorker() {
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        assertThat(repo.renewLease(RUN, W, Duration.ofMillis(1500))).isTrue();
        verify(jdbc).update(anyString(), eq(1.5), eq(RUN), eq(W));
        assertThat(normalizedUpdateSql()).contains("WHERE id = ? AND worker_id = ? AND status = 'RUNNING'");

        for (AgentRunStatus s : AgentRunStatus.values()) {
            if (s.terminal()) {
                assertThat(repo.finishOwned(RUN, W, s, 10, null, null)).isTrue();
                verify(jdbc).update(anyString(), eq(s.name()), eq(10), eq(null), eq(null), eq(RUN), eq(W));
            } else {
                assertThatThrownBy(() -> repo.finishOwned(RUN, W, s, 0, null, null))
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
        assertThat(normalizedUpdateSql()).contains("lease_expires_at = NULL", "WHERE id = ? AND worker_id = ? AND status = 'RUNNING'");
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(0);
        assertThat(repo.renewLease(RUN, W, Duration.ofSeconds(1))).isFalse();
        assertThat(repo.finishOwned(RUN, W, AgentRunStatus.FAILED, null, null, AgentErrorCode.TOOL_FAILED)).isFalse();
    }

    @Test
    void finishSerializesOnlyTheValidatedReportWithTheProjectMapper() {
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        ReviewReport report = new ReviewReport("summary", List.of(new ReviewReport.ValidatedFinding("src/A.java", 2,
                ReviewReport.Scope.LINE, ReviewReport.Severity.HIGH, "t", "e", null)),
                new ReviewReport.Validation(1, 1, Map.of(), false));
        repo.finishOwned(RUN, W, AgentRunStatus.INCOMPLETE, 1234, report, AgentErrorCode.COVERAGE_INCOMPLETE);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(anyString(), args.capture());
        assertThat(json.readValue((String) args.getValue()[2], ReviewReport.class)).isEqualTo(report);
        assertThat(args.getValue()[0]).isEqualTo("INCOMPLETE");
        assertThat(args.getValue()[3]).isEqualTo("COVERAGE_INCOMPLETE");
    }

    @Test
    void failQueuedOnlyTouchesAnUnclaimedRunOfThisUser() {
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        assertThat(repo.failQueued(RUN, 7L, AgentErrorCode.AGENT_BUSY)).isTrue();
        verify(jdbc).update(anyString(), eq("AGENT_BUSY"), eq(RUN), eq(7L));
        assertThat(normalizedUpdateSql()).contains("WHERE id = ? AND user_id = ? AND status = 'QUEUED'");
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(0);
        assertThat(repo.failQueued(RUN, 7L, AgentErrorCode.AGENT_BUSY)).isFalse();
    }

    @Test
    void recoveryUsesSkipLockedAndOnlyExpiredLeases() {
        when(jdbc.queryForList(anyString(), eq(UUID.class), any(Object[].class))).thenReturn(List.of(RUN));
        assertThat(repo.recoverExpired(W, 20)).containsExactly(RUN);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForList(sql.capture(), eq(UUID.class), eq(20), eq(W));
        assertThat(sql.getValue()).contains("FOR UPDATE SKIP LOCKED",
                "lease_expires_at IS NULL OR lease_expires_at < now()", "SET status = 'INTERRUPTED'",
                "error_code = 'WORKER_LOST'");
        assertThat(lastTransaction().getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Test
    void everyWorkerOwnedStatementIsFencedByAnUnexpiredLease() throws Exception {
        for (String name : new String[]{"RENEW_LEASE", "FINISH_OWNED", "FIND_RUN_FOR_WORKER", "RECORD_STEP_USED", "COMPLETE_STEP"}) {
            java.lang.reflect.Field f = AgentRunRepository.class.getDeclaredField(name);
            f.setAccessible(true);
            String sql = (String) f.get(null);
            assertThat(sql).as(name).containsPattern("lease_expires_at > now\\(\\)").contains("worker_id = ?");
        }
    }

    @Test
    void thereIsNoUnconditionalRecovery() {
        assertThat(AgentRunRepository.class.getDeclaredMethods()).extracting(java.lang.reflect.Method::getName)
                .noneMatch(n -> n.toLowerCase().contains("unfinished") || n.equals("markRunning") || n.equals("finish"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void runAndStepLookupsAreScopedToTheUser() {
        when(jdbc.query(anyString(), any(RowMapper.class), any(), any())).thenReturn(List.of());
        assertThat(repo.findRun(RUN, 99L)).isEmpty();
        assertThat(repo.findSteps(RUN, 99L)).isEmpty();
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc, times(2)).query(sql.capture(), any(RowMapper.class), eq(RUN), eq(99L));
        assertThat(sql.getAllValues().get(0)).contains("WHERE id = ? AND user_id = ?");
        assertThat(sql.getAllValues().get(1)).contains("JOIN agent_runs r", "r.user_id = ?", "ORDER BY s.step_no");
    }

    @Test
    @SuppressWarnings("unchecked")
    void nullStepMetricsStayNull() throws Exception {
        ArgumentCaptor<RowMapper<AgentRunRepository.StepRow>> mapper = ArgumentCaptor.forClass(RowMapper.class);
        when(jdbc.query(anyString(), mapper.capture(), any(), any())).thenReturn(List.of());
        repo.findSteps(RUN, 7L);
        ResultSet rs = mock(ResultSet.class);
        when(rs.getLong("id")).thenReturn(5L);
        when(rs.getInt("step_no")).thenReturn(1);
        when(rs.getString("tool")).thenReturn("readFile");
        when(rs.getString("input_json")).thenReturn("{}");
        when(rs.getString("status")).thenReturn("STARTED");
        when(rs.getObject("output_chars", Integer.class)).thenReturn(null);
        when(rs.getObject("duration_ms", Integer.class)).thenReturn(null);
        when(rs.getTimestamp("started_at")).thenReturn(Timestamp.from(Instant.EPOCH));
        AgentRunRepository.StepRow row = mapper.getValue().mapRow(rs, 0);
        assertThat(row.durationMs()).isNull();
        assertThat(row.outputChars()).isNull();
    }

    // ------------------------------------------------------------------ steps

    @Test
    void startStepCommitsAStartedRowOnARunThisWorkerOwns() {
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class))).thenReturn(55L);
        long id = repo.startStep(RUN, 7L, W, 3, "readFile", Map.of("path", "src/A.java", "startLine", 1));
        assertThat(id).isEqualTo(55L);

        InOrder order = inOrder(tm, jdbc);
        order.verify(tm).getTransaction(any());
        ArgumentCaptor<String> used = ArgumentCaptor.forClass(String.class);
        order.verify(jdbc).update(used.capture(), eq(3), eq(RUN), eq(7L), eq(W));
        ArgumentCaptor<String> insert = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        order.verify(jdbc).queryForObject(insert.capture(), eq(Long.class), args.capture());
        order.verify(tm).commit(any());
        assertThat(used.getValue()).contains("GREATEST(steps_used, ?)", "worker_id = ?", "status = 'RUNNING'");
        assertThat(insert.getValue()).contains("'STARTED'").doesNotContain("output_chars", "duration_ms");
        assertThat(json.readValue((String) args.getValue()[3], Map.class)).containsOnlyKeys("path", "startLine");
        assertThat(lastTransaction().getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Test
    void startStepFailsUnlessTheRunIsRunningAndOwned() {
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(0);
        assertThatThrownBy(() -> repo.startStep(RUN, 7L, W, 1, "readFile", Map.of()))
                .isInstanceOf(IllegalStateException.class);
        verify(jdbc, never()).queryForObject(anyString(), eq(Long.class), any(Object[].class));
        verify(tm).rollback(any());
    }

    @Test
    void stepInputIsAllowlisted() {
        assertThatThrownBy(() -> repo.startStep(RUN, 7L, W, 1, "readFile", Map.of("content", "class A {}")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.startStep(RUN, 7L, W, 1, "searchCode", Map.of("query", "secret")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.startStep(RUN, 7L, W, 1, "readFile", Map.of("path", "x".repeat(301))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.startStep(RUN, 7L, W, 16, "readFile", Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void completeStepUpdatesTheSameStartedRowOfAnOwnedRun() {
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        repo.completeStep(55L, RUN, W, AgentStepStatus.OK, 1234, null, 87L);
        verify(jdbc).update(anyString(), eq("OK"), eq(1234), eq(null), eq(87), eq(55L), eq(RUN), eq(W));
        assertThat(updateSql()).startsWith("UPDATE agent_steps")
                .contains("s.status = 'STARTED'", "r.worker_id = ?", "r.status = 'RUNNING'").doesNotContain("INSERT");
    }

    @Test
    void completeStepRejectsNonTerminalStatusesAndMissingRows() {
        assertThatThrownBy(() -> repo.completeStep(55L, RUN, W, AgentStepStatus.STARTED, 1, null, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.completeStep(55L, RUN, W, AgentStepStatus.OK, -1, null, 1))
                .isInstanceOf(IllegalArgumentException.class);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(0);
        assertThatThrownBy(() -> repo.completeStep(55L, RUN, W, AgentStepStatus.ERROR, 0, AgentErrorCode.NOT_FOUND, 1))
                .isInstanceOf(IllegalStateException.class);
    }
}
