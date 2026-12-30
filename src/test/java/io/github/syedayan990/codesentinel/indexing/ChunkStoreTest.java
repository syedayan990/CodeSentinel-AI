package io.github.syedayan990.codesentinel.indexing;

import io.github.syedayan990.codesentinel.indexing.chunking.CodeChunk;
import io.github.syedayan990.codesentinel.indexing.chunking.EmbeddedChunk;
import io.github.syedayan990.codesentinel.indexing.chunking.SymbolEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ParameterizedPreparedStatementSetter;

import java.sql.PreparedStatement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * ChunkStore against a mocked JdbcTemplate: verifies delete-then-insert
 * ordering and parameter mapping. Transactional atomicity against real
 * PostgreSQL is NOT covered here (see manual steps in the audit report).
 */
@ExtendWith(MockitoExtension.class)
class ChunkStoreTest {

    @Mock
    private JdbcTemplate jdbc;

    @Test
    @SuppressWarnings("unchecked")
    void replaceRepoIndexDeletesOldRowsThenInsertsNewOnes() throws Exception {
        ChunkStore store = new ChunkStore(jdbc);
        CodeChunk c = new CodeChunk("src/A.java", "java", "METHOD", "A.m", 3, 9, "void m(){}");
        EmbeddedChunk ec = new EmbeddedChunk(c, "hash1", new float[]{0.5f, -1.0f});
        SymbolEntry s = new SymbolEntry("A", "CLASS", null, "src/A.java", 1, "class A");

        store.replaceRepoIndex(1L, "sha1", "text-embedding-3-small", List.of(ec), List.of(s));

        InOrder order = inOrder(jdbc);
        order.verify(jdbc).update("DELETE FROM code_chunks WHERE repo_id = ?", 1L);
        order.verify(jdbc).update("DELETE FROM symbols WHERE repo_id = ?", 1L);

        ArgumentCaptor<ParameterizedPreparedStatementSetter<EmbeddedChunk>> chunkSetter =
                ArgumentCaptor.forClass(ParameterizedPreparedStatementSetter.class);
        order.verify(jdbc).batchUpdate(contains("INSERT INTO code_chunks"),
                eq(List.of(ec)), eq(200), chunkSetter.capture());

        ArgumentCaptor<ParameterizedPreparedStatementSetter<SymbolEntry>> symbolSetter =
                ArgumentCaptor.forClass(ParameterizedPreparedStatementSetter.class);
        order.verify(jdbc).batchUpdate(contains("INSERT INTO symbols"),
                eq(List.of(s)), eq(500), symbolSetter.capture());

        PreparedStatement ps = mock(PreparedStatement.class);
        chunkSetter.getValue().setValues(ps, ec);
        verify(ps).setLong(1, 1L);
        verify(ps).setString(2, "src/A.java");
        verify(ps).setString(3, "java");
        verify(ps).setString(4, "METHOD");
        verify(ps).setString(5, "A.m");
        verify(ps).setInt(6, 3);
        verify(ps).setInt(7, 9);
        verify(ps).setString(8, "void m(){}");
        verify(ps).setString(9, "hash1");
        verify(ps).setString(10, "sha1");
        verify(ps).setString(11, "text-embedding-3-small");
        verify(ps).setString(12, "[0.5,-1.0]");

        PreparedStatement ps2 = mock(PreparedStatement.class);
        symbolSetter.getValue().setValues(ps2, s);
        verify(ps2).setLong(1, 1L);
        verify(ps2).setString(2, "A");
        verify(ps2).setString(3, "CLASS");
        verify(ps2).setString(4, null);
        verify(ps2).setString(5, "src/A.java");
        verify(ps2).setInt(6, 1);
        verify(ps2).setString(7, "class A");
    }

    @Test
    void replaceWithEmptyListsStillClearsRepo() {
        ChunkStore store = new ChunkStore(jdbc);

        store.replaceRepoIndex(2L, "sha", "m", List.of(), List.of());

        verify(jdbc).update("DELETE FROM code_chunks WHERE repo_id = ?", 2L);
        verify(jdbc).update("DELETE FROM symbols WHERE repo_id = ?", 2L);
        verify(jdbc).batchUpdate(contains("INSERT INTO code_chunks"), eq(List.<EmbeddedChunk>of()), eq(200), any());
    }

    @Test
    void vectorLiteralFormat() {
        assertThat(ChunkStore.toVectorLiteral(new float[]{})).isEqualTo("[]");
        assertThat(ChunkStore.toVectorLiteral(new float[]{1f})).isEqualTo("[1.0]");
        assertThat(ChunkStore.toVectorLiteral(new float[]{1f, 2.5f, -3f})).isEqualTo("[1.0,2.5,-3.0]");
    }

    // ---- reuse lookup ----

    @Test
    void theReuseLookupReadsOnlyThisRepositoryAndModelAndNeverTheContent() {
        ChunkStore store = new ChunkStore(jdbc);
        java.util.Map<String, float[]> out = store.findReusableEmbeddings(1L, "text-embedding-3-small",
                List.of("h1", "h2", "h1"));
        assertThat(out).isEmpty();      // the mocked JdbcTemplate returns no rows
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(), any(org.springframework.jdbc.core.PreparedStatementSetter.class),
                any(org.springframework.jdbc.core.RowCallbackHandler.class));
        assertThat(sql.getValue()).contains("WHERE repo_id = ? AND embedding_model = ? AND content_hash = ANY(?)")
                .contains("SELECT DISTINCT ON (content_hash) content_hash, embedding::text")
                .doesNotContain("content,").doesNotContain("SELECT content ");

        org.mockito.Mockito.verifyNoMoreInteractions(jdbc);
        assertThat(store.findReusableEmbeddings(1L, "m", List.of())).isEmpty();
        assertThat(store.findReusableEmbeddings(null, "m", List.of("h"))).isEmpty();
    }

    @Test
    void storedVectorsRoundTripExactlyAndAnythingElseIsNotReused() {
        float[] v = new float[ChunkEmbedder.DIMENSIONS];
        for (int i = 0; i < v.length; i++) {
            v[i] = (float) Math.sin(i) / 7f;
        }
        assertThat(ChunkStore.parseVector(ChunkStore.toVectorLiteral(v))).containsExactly(v);
        assertThat(ChunkStore.parseVector("[1.0,2.0]")).isNull();                 // wrong dimensions
        assertThat(ChunkStore.parseVector("not a vector")).isNull();
        assertThat(ChunkStore.parseVector(null)).isNull();
    }
}
