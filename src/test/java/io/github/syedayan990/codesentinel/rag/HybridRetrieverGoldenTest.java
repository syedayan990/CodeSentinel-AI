package io.github.syedayan990.codesentinel.rag;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.stubbing.Answer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * GOLDEN behaviour of HybridRetriever.retrieve, written against the implementation
 * before the vector-only / keyword-only extraction and the keyword-evidence lookup
 * were added. It pins exact candidate ids, order, RRF scores (bit-exact doubles),
 * distances, keyword ranks, result counts, the SQL issued, its order, and the
 * repository / user filter parameters bound to every query. Any refactor of the
 * retrieval path must keep this test passing unchanged.
 */
@ExtendWith(MockitoExtension.class)
@org.mockito.junit.jupiter.MockitoSettings(strictness = org.mockito.quality.Strictness.LENIENT)
class HybridRetrieverGoldenTest {

    private static final long USER = 7L;
    private static final long REPO = 10L;
    private static final String QUESTION = "Where is `Refund.apply` called from OrderService for partial refunds?";

    @Mock
    private JdbcTemplate jdbc;

    private HybridRetriever retriever;
    private final List<String> calls = new ArrayList<>();
    private final List<Object[]> params = new ArrayList<>();

    @BeforeEach
    void setUp() {
        retriever = new HybridRetriever(jdbc, new KeywordQueryBuilder(), RagTestFixtures.props(24000));
    }

    private static float[] vector() {
        float[] v = new float[1536];
        Arrays.fill(v, 0.01f);
        return v;
    }

    private static ResultSet row(long id, double score, String ident, int matchRank) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getLong("id")).thenReturn(id);
        when(rs.getString("file_path")).thenReturn("src/F" + id + ".java");
        when(rs.getString("symbol_name")).thenReturn("S" + id);
        when(rs.getString("chunk_type")).thenReturn("METHOD");
        when(rs.getInt("start_line")).thenReturn(1);
        when(rs.getInt("end_line")).thenReturn(9);
        when(rs.getString("content")).thenReturn("body" + id);
        when(rs.getString("commit_sha")).thenReturn(RagTestFixtures.SHA);
        when(rs.getDouble("score")).thenReturn(score);
        when(rs.getString("ident")).thenReturn(ident);
        when(rs.getInt("match_rank")).thenReturn(matchRank);
        return rs;
    }

    /** Records the call, then maps the given (id, score) rows with the production RowMapper. */
    private Answer<List<Object>> hits(String name, double[][] rows) {
        return inv -> {
            calls.add(name);
            Object[] args = inv.getArguments();
            params.add(Arrays.copyOfRange(args, 2, args.length));
            RowMapper<?> mapper = inv.getArgument(1);
            List<Object> out = new ArrayList<>();
            for (int i = 0; i < rows.length; i++) {
                out.add(mapper.mapRow(row((long) rows[i][0], rows[i][1], null, 0), i));
            }
            return out;
        };
    }

    @SuppressWarnings("unchecked")
    private void stubAllThreePaths() throws Exception {
        when(jdbc.query(contains("embedding <=>"), any(RowMapper.class), any(), any(), any(), any(), any()))
                .thenAnswer(hits("vector", new double[][]{{3, 0.30}, {1, 0.10}, {5, 0.50}, {2, 0.20}, {4, 0.40}}));
        when(jdbc.query(contains("ts_rank_cd"), any(RowMapper.class), any(), any(), any(), any()))
                .thenAnswer(hits("keyword", new double[][]{{3, 0.9}, {6, 0.5}, {1, 0.1}}));

        Connection connection = mock(Connection.class);
        when(connection.createArrayOf(anyString(), any())).thenAnswer(inv -> {
            Array a = mock(Array.class);
            when(a.getArray()).thenReturn(inv.getArgument(1));
            return a;
        });
        when(jdbc.query(contains("unnest(?::text[])"), any(PreparedStatementSetter.class), any(RowMapper.class)))
                .thenAnswer(inv -> {
                    calls.add("identifier");
                    PreparedStatement ps = mock(PreparedStatement.class);
                    when(ps.getConnection()).thenReturn(connection);
                    List<Object> bound = new ArrayList<>();
                    org.mockito.Mockito.doAnswer(a -> bound.add(((Array) a.getArgument(1)).getArray()))
                            .when(ps).setArray(org.mockito.ArgumentMatchers.anyInt(), any(Array.class));
                    org.mockito.Mockito.doAnswer(a -> bound.add(a.getArgument(1)))
                            .when(ps).setLong(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyLong());
                    org.mockito.Mockito.doAnswer(a -> bound.add(a.getArgument(1)))
                            .when(ps).setInt(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt());
                    ((PreparedStatementSetter) inv.getArgument(1)).setValues(ps);
                    params.add(bound.toArray());
                    RowMapper<?> mapper = inv.getArgument(2);
                    return List.of(
                            mapper.mapRow(row(7, 0, "Refund.apply", 1), 0),
                            mapper.mapRow(row(6, 0, "OrderService", 1), 1),
                            mapper.mapRow(row(8, 0, "OrderService", 2), 2),
                            mapper.mapRow(row(7, 0, "Refund", 2), 3));
                });
        org.mockito.Mockito.doAnswer(inv -> {
            calls.add("execute:" + inv.getArgument(0));
            return null;
        }).when(jdbc).execute(anyString());
    }

    @Test
    void hybridRankingIdsOrderScoresAndCountsArePreservedExactly() throws Exception {
        stubAllThreePaths();

        RetrievalResult rr = retriever.retrieve(USER, REPO, QUESTION, vector());

        // Pinned identifier chunks first (SQL order), then RRF; the 1 / 3 tie keeps insertion order.
        assertThat(rr.chunks()).extracting(sc -> sc.chunk().id()).containsExactly(7L, 6L, 8L, 1L, 3L, 2L, 4L, 5L);
        assertThat(rr.chunks()).extracting(ScoredChunk::rrfScore).containsExactly(
                0.0 + 1.0 / 61,                       // 7: identifier #1
                0.0 + 1.0 / 62 + 1.0 / 62,            // 6: keyword #2, identifier #2
                0.0 + 1.0 / 63,                       // 8: identifier #3
                0.0 + 1.0 / 61 + 1.0 / 63,            // 1: vector #1, keyword #3
                0.0 + 1.0 / 63 + 1.0 / 61,            // 3: vector #3, keyword #1
                0.0 + 1.0 / 62,                       // 2: vector #2
                0.0 + 1.0 / 64,                       // 4: vector #4
                0.0 + 1.0 / 65);                      // 5: vector #5
        assertThat(rr.chunks()).extracting(ScoredChunk::vectorDistance)
                .containsExactly(null, null, null, 0.10, 0.30, 0.20, 0.40, 0.50);
        assertThat(rr.chunks()).extracting(ScoredChunk::keywordRank)
                .containsExactly(null, 2.0, null, 3.0, 1.0, null, null, null);
        assertThat(rr.vectorHits()).isEqualTo(5);
        assertThat(rr.keywordHits()).isEqualTo(3);
        assertThat(rr.identifierHits()).isEqualTo(3);
        assertThat(rr.bestDistance()).isEqualTo(0.10);
    }

    @Test
    void queriesRunInOrderWithRepositoryAndUserFiltersBoundOnEveryQuery() throws Exception {
        stubAllThreePaths();
        String literal = VectorLiteral.of(vector());
        String tsQuery = new KeywordQueryBuilder().build(QUESTION);
        QuestionIdentifiers ids = QuestionIdentifiers.parse(QUESTION);

        retriever.retrieve(USER, REPO, QUESTION, vector());

        assertThat(calls).containsExactly(
                "execute:SET LOCAL hnsw.iterative_scan = relaxed_order", "vector", "keyword", "identifier");
        assertThat(params.get(0)).containsExactly(literal, REPO, USER, literal, 20);
        assertThat(params.get(1)).containsExactly(tsQuery, REPO, USER, 20);
        assertThat(params.get(2)).containsExactly(
                ids.symbols().toArray(), ids.pathFragments().toArray(), REPO, USER, HybridRetriever.IDENTIFIER_FETCH_LIMIT);
        // No JdbcTemplate call happened besides the recorded ones (an extra query would fail here).
        assertThat(org.mockito.Mockito.mockingDetails(jdbc).getInvocations()).hasSize(calls.size());
    }

    @Test
    @SuppressWarnings("unchecked")
    void questionWithoutKeywordsOrIdentifiersIssuesOnlyTheVectorQuery() throws Exception {
        when(jdbc.query(contains("embedding <=>"), any(RowMapper.class), any(), any(), any(), any(), any()))
                .thenAnswer(hits("vector", new double[][]{{2, 0.2}, {1, 0.1}}));
        org.mockito.Mockito.doAnswer(inv -> {
            calls.add("execute");
            return null;
        }).when(jdbc).execute(anyString());

        RetrievalResult rr = retriever.retrieve(USER, REPO, "what is this", vector());

        assertThat(calls).containsExactly("execute", "vector");
        assertThat(rr.chunks()).extracting(sc -> sc.chunk().id()).containsExactly(1L, 2L);
        assertThat(rr.chunks()).extracting(ScoredChunk::rrfScore).containsExactly(0.0 + 1.0 / 61, 0.0 + 1.0 / 62);
        assertThat(rr.keywordHits()).isZero();
        assertThat(rr.identifierHits()).isZero();
        // No JdbcTemplate call happened besides the recorded ones (an extra query would fail here).
        assertThat(org.mockito.Mockito.mockingDetails(jdbc).getInvocations()).hasSize(calls.size());
    }
}
