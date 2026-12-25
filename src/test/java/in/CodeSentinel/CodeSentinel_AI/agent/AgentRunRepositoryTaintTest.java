package in.CodeSentinel.CodeSentinel_AI.agent;

import in.CodeSentinel.CodeSentinel_AI.guard.TaintLabel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Array;
import java.sql.ResultSet;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Part 9 Step 4: the taint SQL contract of AgentRunRepository with a mocked JdbcTemplate (no database). */
class AgentRunRepositoryTaintTest {

    private static final UUID RUN = UUID.fromString("00000000-0000-0000-0000-000000000077");
    private static final String W = "host:1:abcd1234";

    private JdbcTemplate jdbc;
    private PlatformTransactionManager tm;
    private AgentRunRepository repo;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        repo = new AgentRunRepository(jdbc, JsonMapper.builder().build(), tm);
    }

    private static String normalized(String sql) {
        return sql.replaceAll("\\s+", " ").strip();
    }

    @Test
    void recordTaintIsASortedUnionFencedByRunWorkerRunningAndAClockTimestampLease() {
        String sql = normalized(AgentRunRepository.RECORD_TAINT);

        assertThat(sql).startsWith("UPDATE agent_runs SET taint_labels = ARRAY(")
                .contains("SELECT DISTINCT l FROM unnest(taint_labels || string_to_array(?, ',')) AS l ORDER BY l")
                .contains("WHERE id = ? AND worker_id = ? AND status = 'RUNNING'"
                        + " AND lease_expires_at > clock_timestamp()")
                .doesNotContain("now()");
    }

    @Test
    void recordTaintSendsSortedNamesInItsOwnTransactionAndReportsOwnership() {
        when(jdbc.update(eq(AgentRunRepository.RECORD_TAINT), any(Object[].class))).thenReturn(1);

        boolean owned = repo.recordTaint(RUN, W,
                EnumSet.of(TaintLabel.UNTRUSTED_REPO_CONTENT, TaintLabel.HIDDEN_TEXT, TaintLabel.INJECTION_SUSPECTED));

        assertThat(owned).isTrue();
        verify(jdbc).update(AgentRunRepository.RECORD_TAINT,
                "HIDDEN_TEXT,INJECTION_SUSPECTED,UNTRUSTED_REPO_CONTENT", RUN, W);
        ArgumentCaptor<TransactionDefinition> def = ArgumentCaptor.forClass(TransactionDefinition.class);
        verify(tm).getTransaction(def.capture());
        assertThat(def.getValue().getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Test
    void zeroRowsMeansTheWorkerNoLongerOwnsTheRunningRun() {
        when(jdbc.update(eq(AgentRunRepository.RECORD_TAINT), any(Object[].class))).thenReturn(0);

        assertThat(repo.recordTaint(RUN, W, Set.of(TaintLabel.UNTRUSTED_REPO_CONTENT))).isFalse();
    }

    @Test
    void anEmptySetWritesNothingAndInvalidInputIsRejected() {
        assertThat(repo.recordTaint(RUN, W, Set.of())).isTrue();
        verify(jdbc, never()).update(anyString(), any(Object[].class));

        assertThatThrownBy(() -> repo.recordTaint(null, W, Set.of(TaintLabel.HIDDEN_TEXT)))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> repo.recordTaint(RUN, " ", Set.of(TaintLabel.HIDDEN_TEXT)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repo.recordTaint(RUN, W, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> repo.recordTaint(RUN, W, new java.util.HashSet<>(java.util.Arrays.asList(
                TaintLabel.HIDDEN_TEXT, null)))).isInstanceOf(NullPointerException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void findTaintLabelsIsScopedToTheRunAndItsOwner() throws Exception {
        when(jdbc.query(eq(AgentRunRepository.FIND_TAINT), any(RowMapper.class), eq(RUN), eq(7L)))
                .thenAnswer(inv -> {
                    ResultSet rs = mock(ResultSet.class);
                    Array array = mock(Array.class);
                    when(array.getArray()).thenReturn(new String[]{"INJECTION_SUSPECTED", "UNTRUSTED_REPO_CONTENT"});
                    when(rs.getArray(1)).thenReturn(array);
                    return List.of(((RowMapper<Set<TaintLabel>>) inv.getArgument(1)).mapRow(rs, 0));
                });

        assertThat(repo.findTaintLabels(RUN, 7L))
                .containsExactly(TaintLabel.UNTRUSTED_REPO_CONTENT, TaintLabel.INJECTION_SUSPECTED);
        assertThat(repo.findTaintLabels(RUN, 8L)).isEmpty();    // another user's run: no row
        assertThat(normalized(AgentRunRepository.FIND_TAINT))
                .isEqualTo("SELECT taint_labels FROM agent_runs WHERE id = ? AND user_id = ?");
    }

    @Test
    void storedValuesAreParsedFailClosed() throws Exception {
        assertThat(AgentRunRepository.parseTaintLabels(null)).isEmpty();
        assertThat(AgentRunRepository.parseTaintLabels(array())).isEmpty();
        assertThat(AgentRunRepository.parseTaintLabels(array("SECRET_MASKED")))
                .containsExactly(TaintLabel.SECRET_MASKED);
        assertThatThrownBy(() -> AgentRunRepository.parseTaintLabels(array("SECRET_MASKED", "FUTURE_LABEL")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> AgentRunRepository.parseTaintLabels(array("SECRET_MASKED", null)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> AgentRunRepository.parseTaintLabels(arrayOf(5)))      // not a text[]
                .isInstanceOf(IllegalStateException.class);
        assertThat(AgentRunRepository.taintCsv(EnumSet.allOf(TaintLabel.class)))
                .isEqualTo("HIDDEN_TEXT,INJECTION_SUSPECTED,SECRET_MASKED,UNTRUSTED_REPO_CONTENT");
    }

    private static Array array(String... values) throws Exception {
        Array a = mock(Array.class);
        when(a.getArray()).thenReturn(values);
        return a;
    }

    private static Array arrayOf(Object raw) throws Exception {
        Array a = mock(Array.class);
        when(a.getArray()).thenReturn(raw);
        return a;
    }
}
