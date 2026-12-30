package io.github.syedayan990.codesentinel.rag;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.ResultSetExtractor;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** SQL contract of HybridRetriever.evidenceSource (the not-found gate's R3/R4 counts). */
@ExtendWith(MockitoExtension.class)
class HybridRetrieverEvidenceTest {

    private static final long USER = 7L;
    private static final long REPO = 10L;

    @Mock
    private JdbcTemplate jdbc;

    private NotFoundGate.EvidenceSource source;

    @BeforeEach
    void setUp() {
        source = new HybridRetriever(jdbc, new KeywordQueryBuilder(), RagTestFixtures.props(24000))
                .evidenceSource(USER, REPO);
    }

    @Test
    void everyQueryIsScopedToTheRepositoryAndOwner() {
        for (String sql : List.of(HybridRetriever.EVIDENCE_TOTAL_SQL, HybridRetriever.EVIDENCE_FREQUENCY_SQL,
                HybridRetriever.EVIDENCE_COVERAGE_SQL)) {
            assertThat(sql).contains("JOIN repos r ON r.id = c.repo_id")
                    .contains("c.repo_id = ? AND r.user_id = ?");
        }
    }

    @Test
    void totalIsCountedForTheAuthorizedRepositoryOnceAndCached() {
        when(jdbc.queryForObject(HybridRetriever.EVIDENCE_TOTAL_SQL, Integer.class, REPO, USER)).thenReturn(1020);

        assertThat(source.totalChunks()).isEqualTo(1020);
        assertThat(source.totalChunks()).isEqualTo(1020);

        verify(jdbc, times(1)).queryForObject(HybridRetriever.EVIDENCE_TOTAL_SQL, Integer.class, REPO, USER);
    }

    @Test
    void literalAndWordFrequenciesBindRepositoryOwnerAndTheTermAsParameters() {
        QueryTerms terms = QueryTerms.of("Where is IDEMPOTENCY_MISMATCH thrown?");
        when(jdbc.queryForObject(HybridRetriever.EVIDENCE_FREQUENCY_SQL, Integer.class, REPO, USER,
                "idempotency & mismatch")).thenReturn(2);
        when(jdbc.queryForObject(HybridRetriever.EVIDENCE_FREQUENCY_SQL, Integer.class, REPO, USER,
                "thrown:*")).thenReturn(37);

        assertThat(source.literalFrequency(terms.literals().get(0))).isEqualTo(2);
        assertThat(source.wordFrequency(terms.contentWords().get(0))).isEqualTo(37);
        // The term is never concatenated into the SQL text.
        assertThat(HybridRetriever.EVIDENCE_FREQUENCY_SQL).doesNotContain("idempotency").contains("to_tsquery('simple', ?)");
    }

    @Test
    @SuppressWarnings("unchecked")
    void coverageBindsWordsAsATextArrayPlusRepositoryAndOwner() throws Exception {
        Connection connection = mock(Connection.class);
        Array array = mock(Array.class);
        when(connection.createArrayOf(eq("text"), any())).thenReturn(array);
        PreparedStatement ps = mock(PreparedStatement.class);
        when(ps.getConnection()).thenReturn(connection);
        when(jdbc.query(eq(HybridRetriever.EVIDENCE_COVERAGE_SQL), any(PreparedStatementSetter.class),
                any(ResultSetExtractor.class))).thenAnswer(inv -> {
                    ((PreparedStatementSetter) inv.getArgument(1)).setValues(ps);
                    return 3;
                });
        List<QueryTerms.ContentWord> words = QueryTerms.of("bulkhead concurrent limit").contentWords();

        assertThat(source.bestChunkCoverage(words)).isEqualTo(3);

        verify(connection).createArrayOf("text", new Object[]{"bulkhead:*", "concurrent:*", "limit"});
        verify(ps).setArray(1, array);
        verify(ps).setLong(2, REPO);
        verify(ps).setLong(3, USER);
    }

    @Test
    void emptyInputsIssueNoQueries() {
        assertThat(source.bestChunkCoverage(List.of())).isZero();
        assertThat(source.literalFrequency(new QueryTerms.Literal("x", List.of()))).isZero();
        verifyNoInteractions(jdbc);
    }

    @Test
    void missingCountsAreTreatedAsZero() {
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(null);
        assertThat(source.totalChunks()).isZero();
    }
}
