package in.CodeSentinel.CodeSentinel_AI.rag;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.stubbing.Answer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * HybridRetriever against a mocked JdbcTemplate. The production RowMapper is
 * exercised against mocked ResultSets.
 *
 * NOT verified here (DB-only): pgvector cosine distances, HNSW iterative scan
 * behaviour, to_tsquery/ts_rank_cd semantics, the V4 search_tsv column/index,
 * and that the SQL actually parses on PostgreSQL.
 */
@ExtendWith(MockitoExtension.class)
class HybridRetrieverTest {

    private static final String VECTOR_MARKER = "embedding <=>";
    private static final String KEYWORD_MARKER = "ts_rank_cd";
    private static final long USER = 7L;
    private static final long REPO = 10L;

    @Mock
    private JdbcTemplate jdbc;

    private HybridRetriever retriever;

    private record Row(long id, double score) {
    }

    @BeforeEach
    void setUp() {
        retriever = new HybridRetriever(jdbc, new KeywordQueryBuilder(), RagTestFixtures.props(24000));
    }

    private static float[] vector() {
        float[] v = new float[1536];
        Arrays.fill(v, 0.01f);
        return v;
    }

    private static Answer<List<Object>> rows(Row... rows) {
        return inv -> {
            RowMapper<?> mapper = inv.getArgument(1);
            List<Object> out = new ArrayList<>();
            for (int i = 0; i < rows.length; i++) {
                ResultSet rs = mock(ResultSet.class);
                when(rs.getLong("id")).thenReturn(rows[i].id());
                when(rs.getString("file_path")).thenReturn("src/F" + rows[i].id() + ".java");
                when(rs.getString("symbol_name")).thenReturn("S" + rows[i].id());
                when(rs.getString("chunk_type")).thenReturn("METHOD");
                when(rs.getInt("start_line")).thenReturn(1);
                when(rs.getInt("end_line")).thenReturn(9);
                when(rs.getString("content")).thenReturn("body" + rows[i].id());
                when(rs.getString("commit_sha")).thenReturn(RagTestFixtures.SHA);
                when(rs.getDouble("score")).thenReturn(rows[i].score());
                out.add(mapper.mapRow(rs, i));
            }
            return out;
        };
    }

    @SuppressWarnings("unchecked")
    private void stubVector(Row... r) {
        when(jdbc.query(contains(VECTOR_MARKER), any(RowMapper.class), any(), any(), any(), any(), any()))
                .thenAnswer(rows(r));
    }

    @SuppressWarnings("unchecked")
    private void stubKeyword(Row... r) {
        when(jdbc.query(contains(KEYWORD_MARKER), any(RowMapper.class), any(), any(), any(), any()))
                .thenAnswer(rows(r));
    }

    // ---- input validation -------------------------------------------------

    @Test
    void rejectsNullAndWrongDimensionVectorsBeforeTouchingTheDatabase() {
        for (float[] bad : new float[][]{null, new float[0], new float[1535], new float[1537], new float[3072]}) {
            assertThatThrownBy(() -> retriever.retrieve(USER, REPO, "refund", bad))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("1536");
        }
        verifyNoInteractions(jdbc);
    }

    @Test
    void rejectsNonFiniteVectorValuesBeforeTouchingTheDatabase() {
        for (float bad : new float[]{Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
            float[] v = vector();
            v[1535] = bad;
            assertThatThrownBy(() -> retriever.retrieve(USER, REPO, "refund", v))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("non-finite");
        }
        verifyNoInteractions(jdbc);
    }

    @Test
    void vectorLiteralFormat() {
        assertThat(VectorLiteral.of(new float[]{1f, -0.5f, 0f})).isEqualTo("[1.0,-0.5,0.0]");
        assertThat(VectorLiteral.of(new float[0])).isEqualTo("[]");
    }

    // ---- SQL parameterisation / tenant filters ----------------------------

    @Test
    @SuppressWarnings("unchecked")
    void repoAndUserFiltersAreBoundParametersAndQuestionNeverEntersSqlText() {
        stubVector(new Row(1, 0.2));
        stubKeyword(new Row(1, 0.9));
        String hostile = "refundOrder'); DROP TABLE code_chunks; -- & | ! :*";
        float[] v = vector();

        retriever.retrieve(USER, REPO, hostile, v);

        String literal = VectorLiteral.of(v);
        ArgumentCaptor<String> vecSql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(vecSql.capture(), any(RowMapper.class),
                eq(literal), eq(REPO), eq(USER), eq(literal), eq(20));

        ArgumentCaptor<String> kwSql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object> tsq = ArgumentCaptor.forClass(Object.class);
        verify(jdbc).query(kwSql.capture(), any(RowMapper.class),
                tsq.capture(), eq(REPO), eq(USER), eq(20));

        for (String sql : List.of(vecSql.getValue(), kwSql.getValue())) {
            assertThat(sql).contains("JOIN repos r ON r.id = c.repo_id");
            assertThat(sql).contains("c.repo_id = ?");
            assertThat(sql).contains("r.user_id = ?");
            assertThat(sql).doesNotContain("DROP", "refund", "--");
        }
        assertThat(vecSql.getValue()).contains("?::vector").doesNotContain("[");
        assertThat(kwSql.getValue()).contains("to_tsquery('simple', ?)");

        // The user string only reaches SQL as a sanitized bound tsquery value.
        assertThat((String) tsq.getValue()).matches("[a-z0-9:* |]+");
    }

    @Test
    @SuppressWarnings("unchecked")
    void setsHnswIterativeScanBeforeVectorQuery() {
        stubVector();
        retriever.retrieve(USER, REPO, "kya hai?", vector());

        InOrder order = inOrder(jdbc);
        order.verify(jdbc).execute("SET LOCAL hnsw.iterative_scan = relaxed_order");
        order.verify(jdbc).query(contains(VECTOR_MARKER), any(RowMapper.class), any(), any(), any(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void stopwordOnlyQuestionSkipsKeywordQuery() {
        stubVector(new Row(1, 0.3));

        RetrievalResult r = retriever.retrieve(USER, REPO, "what is this? kya hai", vector());

        verify(jdbc, never()).query(contains(KEYWORD_MARKER), any(RowMapper.class), any(), any(), any(), any());
        assertThat(r.keywordHits()).isZero();
        assertThat(r.chunks()).hasSize(1);
        assertThat(r.chunks().get(0).keywordRank()).isNull();
    }

    @Test
    void emptyResultsGiveEmptyChunksAndNullBestDistance() {
        stubVector();
        stubKeyword();

        RetrievalResult r = retriever.retrieve(USER, REPO, "refund order", vector());

        assertThat(r.chunks()).isEmpty();
        assertThat(r.vectorHits()).isZero();
        assertThat(r.keywordHits()).isZero();
        assertThat(r.bestDistance()).isNull();
    }

    // ---- RRF ---------------------------------------------------------------

    @Test
    void reciprocalRankFusionOrdersAndScoresCorrectly() {
        // Vector rows deliberately out of distance order (relaxed_order HNSW).
        stubVector(new Row(1, 0.30), new Row(2, 0.10), new Row(3, 0.20));
        // Keyword rows: ts_rank_cd scores 0.9 / 0.5.
        stubKeyword(new Row(1, 0.9), new Row(4, 0.5));

        RetrievalResult r = retriever.retrieve(USER, REPO, "refund order", vector());

        // After re-sort by distance: 2 (rank1), 3 (rank2), 1 (rank3). Keyword: 1 (rank1), 4 (rank2).
        List<Long> ids = r.chunks().stream().map(c -> c.chunk().id()).toList();
        assertThat(ids).hasSize(4);
        assertThat(ids.subList(0, 2)).containsExactly(1L, 2L);
        assertThat(ids.subList(2, 4)).containsExactlyInAnyOrder(3L, 4L);

        ScoredChunk one = r.chunks().get(0);
        assertThat(one.rrfScore()).isCloseTo(1.0 / 63 + 1.0 / 61, within(1e-12));
        assertThat(r.chunks().get(1).rrfScore()).isCloseTo(1.0 / 61, within(1e-12));

        assertThat(r.vectorHits()).isEqualTo(3);
        assertThat(r.keywordHits()).isEqualTo(2);
        // bestDistance is the true minimum, not the first DB row.
        assertThat(r.bestDistance()).isEqualTo(0.10);

        // Mapper populated chunk fields correctly.
        assertThat(one.chunk().filePath()).isEqualTo("src/F1.java");
        assertThat(one.chunk().commitSha()).isEqualTo(RagTestFixtures.SHA);
    }

    @Test
    void keywordRankIsOrdinalWhileVectorDistanceIsRawDistance() {
        stubVector(new Row(1, 0.30), new Row(2, 0.10));
        stubKeyword(new Row(1, 0.9), new Row(4, 0.5));

        RetrievalResult r = retriever.retrieve(USER, REPO, "refund order", vector());

        ScoredChunk c1 = find(r, 1);
        ScoredChunk c2 = find(r, 2);
        ScoredChunk c4 = find(r, 4);

        assertThat(c1.vectorDistance()).isEqualTo(0.30);
        assertThat(c1.keywordRank()).isEqualTo(1.0);   // not ts_rank_cd 0.9
        assertThat(c4.keywordRank()).isEqualTo(2.0);   // not ts_rank_cd 0.5
        assertThat(c4.vectorDistance()).isNull();
        assertThat(c2.vectorDistance()).isEqualTo(0.10);
        assertThat(c2.keywordRank()).isNull();
    }

    @Test
    void finalTopKLimitsFusedResults() {
        retriever = new HybridRetriever(jdbc, new KeywordQueryBuilder(),
                new RagProperties(20, 20, 2, 60, 0.6, 24000));
        stubVector(new Row(1, 0.1), new Row(2, 0.2), new Row(3, 0.3));
        stubKeyword(new Row(4, 0.9));

        RetrievalResult r = retriever.retrieve(USER, REPO, "refund order", vector());

        assertThat(r.chunks()).hasSize(2);
        assertThat(r.vectorHits()).isEqualTo(3);
    }

    private static ScoredChunk find(RetrievalResult r, long id) {
        return r.chunks().stream().filter(c -> c.chunk().id() == id).findFirst().orElseThrow();
    }

    @Test
    void keywordQueryBuilderHandlesUnusualInputSafely() {
        KeywordQueryBuilder b = new KeywordQueryBuilder();

        assertThat(b.build(null)).isNull();
        assertThat(b.build("")).isNull();
        assertThat(b.build("   ?!  ")).isNull();
        assertThat(b.build("a b c")).isNull();                       // single-char tokens dropped
        assertThat(b.build("ÜberService कैसे 😀")).isEqualTo("ber | service:*"); // non-ASCII letters act as separators
        assertThat(b.build("parseHTTPRequest")).isEqualTo("parse:* | httprequest:*");
        assertThat(b.build("XMLParser getId")).isEqualTo("xmlparser:* | get | id");
        assertThat(b.build("order ORDER Order")).isEqualTo("order:*");   // de-duplicated

        String many = String.join(" ", List.of("alpha", "bravo", "charlie", "delta", "echo", "foxtrot",
                "golf", "hotel", "india", "juliet", "kilo", "lima", "mike", "november"));
        assertThat(b.build(many).split(" \\| ")).hasSize(KeywordQueryBuilder.MAX_TERMS);

        for (String hostile : List.of("a'b\"c", "x)) | (y", "<-> !! & :* \\", "%_ ;--", "\u0000null\u0000byte")) {
            String q = b.build(hostile);
            if (q != null) {
                assertThat(q).matches("[a-z0-9]+(:\\*)?( \\| [a-z0-9]+(:\\*)?)*");
            }
        }
    }

    @Test
    void anyStringQuestionIsAccepted() {
        stubVector();
        assertThat(retriever.retrieve(USER, REPO, "", vector()).chunks()).isEmpty();
        verify(jdbc, never()).query(contains(KEYWORD_MARKER), any(RowMapper.class), anyString(), any(), any(), any());
    }
}
