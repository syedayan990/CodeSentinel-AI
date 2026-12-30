package io.github.syedayan990.codesentinel.rag;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase 2: exact identifier retrieval. Questions naming a class/method put the
 * matching chunk first, without disturbing hybrid vector + full-text RRF.
 * JdbcTemplate is mocked; no database is used.
 */
@ExtendWith(MockitoExtension.class)
class HybridRetrieverIdentifierTest {

    private static final long USER = 7L;
    private static final long REPO = 10L;

    @Mock private JdbcTemplate jdbc;

    private HybridRetriever retriever;

    /** Vector/keyword row: id + score. Identifier row: id, symbol, type, matched ident, rank. */
    private record Row(long id, double score) {
    }

    private record IdRow(long id, String symbol, String type, String ident, int rank) {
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

    private static ResultSet baseRow(long id, String symbol, String type) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getLong("id")).thenReturn(id);
        when(rs.getString("file_path")).thenReturn("src/main/java/acme/F" + id + ".java");
        when(rs.getString("symbol_name")).thenReturn(symbol);
        when(rs.getString("chunk_type")).thenReturn(type);
        when(rs.getInt("start_line")).thenReturn(1);
        when(rs.getInt("end_line")).thenReturn(9);
        when(rs.getString("content")).thenReturn("body" + id);
        when(rs.getString("commit_sha")).thenReturn(RagTestFixtures.SHA);
        return rs;
    }

    private static Answer<List<Object>> rows(Row... rows) {
        return inv -> {
            RowMapper<?> mapper = inv.getArgument(1);
            List<Object> out = new ArrayList<>();
            for (int i = 0; i < rows.length; i++) {
                ResultSet rs = baseRow(rows[i].id(), "S" + rows[i].id(), "METHOD");
                when(rs.getDouble("score")).thenReturn(rows[i].score());
                out.add(mapper.mapRow(rs, i));
            }
            return out;
        };
    }

    private static Answer<List<Object>> idRows(IdRow... rows) {
        return inv -> {
            RowMapper<?> mapper = inv.getArgument(2);
            List<Object> out = new ArrayList<>();
            for (int i = 0; i < rows.length; i++) {
                ResultSet rs = baseRow(rows[i].id(), rows[i].symbol(), rows[i].type());
                when(rs.getString("ident")).thenReturn(rows[i].ident());
                when(rs.getInt("match_rank")).thenReturn(rows[i].rank());
                out.add(mapper.mapRow(rs, i));
            }
            return out;
        };
    }

    @SuppressWarnings("unchecked")
    private void stubVector(Row... r) {
        when(jdbc.query(contains("embedding <=>"), any(RowMapper.class), any(), any(), any(), any(), any()))
                .thenAnswer(rows(r));
    }

    @SuppressWarnings("unchecked")
    private void stubKeyword(Row... r) {
        when(jdbc.query(contains("ts_rank_cd"), any(RowMapper.class), any(), any(), any(), any()))
                .thenAnswer(rows(r));
    }

    @SuppressWarnings("unchecked")
    private void stubIdentifiers(IdRow... r) {
        when(jdbc.query(eq(HybridRetriever.IDENTIFIER_SQL), any(PreparedStatementSetter.class), any(RowMapper.class)))
                .thenAnswer(idRows(r));
    }

    private static List<Long> ids(RetrievalResult r) {
        return r.chunks().stream().map(c -> c.chunk().id()).toList();
    }

    // ---- exact identifiers go first --------------------------------------------------------

    @Test
    void exactMethodMatchIsExcerptOneEvenWhenVectorAndKeywordRankItLow() {
        stubVector(new Row(1, 0.20), new Row(2, 0.25), new Row(3, 0.30));
        stubKeyword(new Row(2, 0.9), new Row(3, 0.8));
        stubIdentifiers(new IdRow(9, "PermissionFilter.requireIndexedRepo", "METHOD", "requireIndexedRepo", 2));

        RetrievalResult r = retriever.retrieve(USER, REPO, "What does requireIndexedRepo do?", vector());

        assertThat(ids(r).get(0)).isEqualTo(9L);
        assertThat(ids(r)).contains(1L, 2L, 3L);          // hybrid results still present
        assertThat(r.identifierHits()).isEqualTo(1);
        assertThat(r.vectorHits()).isEqualTo(3);
        assertThat(r.keywordHits()).isEqualTo(2);
    }

    @Test
    void milestone1ChannelsAreCapturedSeparatelyBeforeFusionWithTheirOwnScoreMeaning() {
        stubVector(new Row(1, 0.20), new Row(2, 0.25), new Row(3, 0.30));
        stubKeyword(new Row(3, 0.9), new Row(4, 0.4));
        // chunk 9 matched by two identifiers (rank 2 and rank 1): one identifier candidate with the best rank
        stubIdentifiers(new IdRow(9, "PermissionFilter.requireIndexedRepo", "METHOD", "requireIndexedRepo", 2),
                new IdRow(9, "PermissionFilter.requireIndexedRepo", "METHOD", "PermissionFilter.requireIndexedRepo", 1),
                new IdRow(5, "PermissionFilter", "TYPE", "PermissionFilter", 1));

        RetrievalResult r = retriever.retrieve(USER, REPO,
                "What does PermissionFilter.requireIndexedRepo do?", vector());

        var vector = r.channels().candidates(io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Channel.VECTOR, 50);
        var keyword = r.channels().candidates(io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Channel.KEYWORD, 50);
        var ident = r.channels().candidates(io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Channel.IDENTIFIER, 50);

        // each channel in its own order, ranks 1-based, its own score meaning, no fusion applied
        assertThat(vector).extracting(c -> c.path()).containsExactly(
                "src/main/java/acme/F1.java", "src/main/java/acme/F2.java", "src/main/java/acme/F3.java");
        assertThat(vector).extracting(c -> c.rank()).containsExactly(1, 2, 3);
        assertThat(vector).extracting(c -> c.score()).containsExactly(0.20, 0.25, 0.30);       // cosine distance
        assertThat(keyword).extracting(c -> c.path()).containsExactly(
                "src/main/java/acme/F3.java", "src/main/java/acme/F4.java");
        assertThat(keyword).extracting(c -> c.score()).containsExactly(0.9, 0.4);              // ts_rank_cd
        assertThat(ident).extracting(c -> c.symbol()).containsExactly(
                "PermissionFilter.requireIndexedRepo", "PermissionFilter");
        assertThat(ident).extracting(c -> c.score()).containsExactly(1.0, 1.0);                // best match rank
        assertThat(ident).extracting(c -> c.startLine(), c -> c.endLine()).containsOnly(
                org.assertj.core.groups.Tuple.tuple(1, 9));

        // the fused list is a different ordering than any single channel (pinned identifier first)
        assertThat(ids(r).get(0)).isEqualTo(9L);
        // bounded: a smaller limit truncates, zero or negative gives nothing
        assertThat(r.channels().candidates(io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Channel.VECTOR, 2))
                .hasSize(2);
        assertThat(r.channels().candidates(io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Channel.VECTOR, 0))
                .isEmpty();
        // no content or chunk id can be carried: CandidateRef has no such fields
        assertThat(io.github.syedayan990.codesentinel.rag.trace.CandidateRef.class.getRecordComponents())
                .extracting(java.lang.reflect.RecordComponent::getName)
                .containsExactly("path", "startLine", "endLine", "symbol", "rank", "score");
    }

    @Test
    void exactClassMatchPinsTheTypeChunkBeforeItsConstructor() {
        stubVector(new Row(1, 0.2));
        stubKeyword(new Row(1, 0.9));
        stubIdentifiers(
                new IdRow(40, "AccountPasswordSync", "TYPE", "AccountPasswordSync", 1),
                new IdRow(41, "AccountPasswordSync.AccountPasswordSync", "METHOD", "AccountPasswordSync", 2));

        RetrievalResult r = retriever.retrieve(USER, REPO, "Explain the AccountPasswordSync class", vector());

        assertThat(ids(r).subList(0, 2)).containsExactly(40L, 41L);
    }

    @Test
    void qualifiedTypeDotMethodQuestionPinsThatMethod() {
        stubVector(new Row(1, 0.2));
        stubKeyword(new Row(1, 0.9));
        stubIdentifiers(new IdRow(55, "Refund.apply", "METHOD", "Refund.apply", 1));

        RetrievalResult r = retriever.retrieve(USER, REPO, "How does Refund.apply work?", vector());

        assertThat(ids(r).get(0)).isEqualTo(55L);
    }

    // ---- ambiguity, caps, packages ------------------------------------------------------------

    @Test
    void commonMethodNameMatchingManySymbolsIsNotPinned() {
        stubVector(new Row(1, 0.2), new Row(2, 0.3));
        stubKeyword(new Row(1, 0.9));
        stubIdentifiers(
                new IdRow(20, "A.route", "METHOD", "route", 2),
                new IdRow(21, "B.route", "METHOD", "route", 2),
                new IdRow(22, "C.route", "METHOD", "route", 2),
                new IdRow(23, "D.route", "METHOD", "route", 2),
                new IdRow(24, "E.route", "METHOD", "route", 2));

        RetrievalResult r = retriever.retrieve(USER, REPO, "What does the route() method return?", vector());

        // Best hybrid match stays first; the five route() chunks are fused, not forced.
        assertThat(ids(r).get(0)).isEqualTo(1L);
        assertThat(r.identifierHits()).isEqualTo(5);
    }

    @Test
    void pinnedChunksAreCappedAtHalfOfFinalTopK() {
        // final-top-k = 8 in the fixtures -> at most 4 pinned; one long method split in 6 windows.
        stubVector(new Row(1, 0.2), new Row(2, 0.3));
        stubKeyword();
        List<IdRow> windows = new ArrayList<>();
        for (long id = 30; id < 36; id++) {
            windows.add(new IdRow(id, "Big.process", "METHOD", "Big.process", 1));
        }
        stubIdentifiers(windows.toArray(IdRow[]::new));

        RetrievalResult r = retriever.retrieve(USER, REPO, "Explain Big.process", vector());

        assertThat(ids(r).subList(0, 4)).containsExactly(30L, 31L, 32L, 33L);
        assertThat(ids(r)).contains(1L, 2L);              // semantic context still fits
        assertThat(r.chunks()).hasSize(8);
    }

    @Test
    void packagePathMatchesAreFusedButNeverPinned() {
        stubVector(new Row(1, 0.2), new Row(2, 0.3));
        stubKeyword(new Row(1, 0.9));
        stubIdentifiers(new IdRow(70, "Billing.charge", "METHOD", "/com/acme/billing/", 3));

        RetrievalResult r = retriever.retrieve(USER, REPO, "What is in com.acme.billing?", vector());

        assertThat(ids(r).get(0)).isEqualTo(1L);
        assertThat(ids(r)).contains(70L);
        assertThat(r.identifierHits()).isEqualTo(1);
    }

    // ---- safety: binding and filters ----------------------------------------------------------

    @Test
    @SuppressWarnings("unchecked")
    void identifierQueryBindsArraysRepoAndUserAndKeepsBothFilters() throws Exception {
        stubVector(new Row(1, 0.2));
        stubKeyword(new Row(1, 0.9));
        stubIdentifiers();

        retriever.retrieve(USER, REPO, "Explain `requireIndexedRepo'); DROP TABLE x; --` in com.acme.secure.Gate", vector());

        ArgumentCaptor<PreparedStatementSetter> setter = ArgumentCaptor.forClass(PreparedStatementSetter.class);
        verify(jdbc).query(eq(HybridRetriever.IDENTIFIER_SQL), setter.capture(), any(RowMapper.class));

        PreparedStatement ps = mock(PreparedStatement.class);
        Connection conn = mock(Connection.class);
        Array arr = mock(Array.class);
        when(ps.getConnection()).thenReturn(conn);
        ArgumentCaptor<Object[]> arrays = ArgumentCaptor.forClass(Object[].class);
        when(conn.createArrayOf(eq("text"), arrays.capture())).thenReturn(arr);

        setter.getValue().setValues(ps);

        verify(ps).setArray(1, arr);
        verify(ps).setArray(2, arr);
        verify(ps).setLong(3, REPO);
        verify(ps).setLong(4, USER);
        verify(ps).setInt(5, HybridRetriever.IDENTIFIER_FETCH_LIMIT);
        assertThat(arrays.getAllValues().get(0)).contains("requireIndexedRepo", "Gate");
        assertThat(arrays.getAllValues().get(1)).contains("/com/acme/secure/");

        String sql = HybridRetriever.IDENTIFIER_SQL;
        assertThat(sql).contains("JOIN repos r ON r.id = c.repo_id")
                .contains("c.repo_id = ?")
                .contains("r.user_id = ?")
                .contains("unnest(?::text[])")
                .doesNotContain("DROP", "requireIndexedRepo");
    }

    @Test
    @SuppressWarnings("unchecked")
    void plainQuestionsDoNotRunTheIdentifierQuery() {
        stubVector(new Row(1, 0.2));
        stubKeyword(new Row(1, 0.9));

        RetrievalResult r = retriever.retrieve(USER, REPO, "how are refunds processed", vector());

        verify(jdbc, never()).query(anyString(), any(PreparedStatementSetter.class), any(RowMapper.class));
        assertThat(r.identifierHits()).isZero();
    }
}
