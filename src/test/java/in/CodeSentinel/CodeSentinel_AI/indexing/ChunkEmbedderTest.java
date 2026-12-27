package in.CodeSentinel.CodeSentinel_AI.indexing;

import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.CodeChunk;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.EmbeddedChunk;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ParameterizedPreparedStatementSetter;

import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AI/RAG fix issue 2 + requirement A: credentials in indexed content are masked BEFORE embedding, and the masked
 * text is at once what is embedded, what the content hash is computed from, and what ChunkStore saves. Masking
 * never changes the line count, so start/end lines stay correct. EmbeddingModel and JdbcTemplate are mocks: no
 * OpenAI call, no database.
 */
class ChunkEmbedderTest {

    private static final String AWS_KEY = "AKIAIOSFODNN7EXAMPLE";

    private final EmbeddingModel model = mock(EmbeddingModel.class);
    private final ChunkEmbedder embedder = new ChunkEmbedder(model, new IndexingProperties("q", 500, 200_000, 64, 0));

    private List<String> stubEmbeddings() {
        List<String> sent = new ArrayList<>();
        when(model.embedForResponse(anyList())).thenAnswer(inv -> {
            List<String> texts = inv.getArgument(0);
            sent.addAll(texts);
            List<Embedding> out = new ArrayList<>();
            for (int i = 0; i < texts.size(); i++) {
                out.add(new Embedding(new float[ChunkEmbedder.DIMENSIONS], i));
            }
            return new EmbeddingResponse(out);
        });
        return sent;
    }

    @Test
    @SuppressWarnings("unchecked")
    void maskedTextIsWhatIsEmbeddedHashedAndSaved() throws Exception {
        String original = String.join("\n",
                "spring:",
                "  datasource:",
                "    password: xyz12345secret",
                "aws:",
                "  access-key: " + AWS_KEY,
                "  region: eu-west-1");
        CodeChunk chunk = new CodeChunk("src/main/resources/application.yml", "yaml", "CONFIG", null, 10, 15, original);
        List<String> sent = stubEmbeddings();

        List<EmbeddedChunk> embedded = embedder.embedAll(List.of(chunk));

        EmbeddedChunk ec = embedded.get(0);
        String saved = ec.chunk().content();

        // 1. masked: neither secret survives, ordinary values do
        assertThat(saved).doesNotContain("xyz12345secret").doesNotContain(AWS_KEY)
                .contains("password: ****").contains("region: eu-west-1").contains("****");
        // line count and line numbers unchanged
        assertThat(saved.split("\n", -1)).hasSize(original.split("\n", -1).length);
        assertThat(ec.chunk().startLine()).isEqualTo(10);
        assertThat(ec.chunk().endLine()).isEqualTo(15);

        // 2. what is embedded (sent to OpenAI) is built from the masked content
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0)).isEqualTo(ec.chunk().embeddingText());
        assertThat(sent.get(0)).doesNotContain("xyz12345secret").doesNotContain(AWS_KEY).contains(saved);

        // 3. the content hash is computed from exactly that masked text
        assertThat(ec.contentHash()).isEqualTo(ChunkEmbedder.sha256(sent.get(0)));

        // 4. ChunkStore writes the masked content into code_chunks.content (and that hash)
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        new ChunkStore(jdbc).replaceRepoIndex(1L, "a".repeat(40), "text-embedding-3-small", embedded, List.of());
        ArgumentCaptor<ParameterizedPreparedStatementSetter<EmbeddedChunk>> setter =
                ArgumentCaptor.forClass(ParameterizedPreparedStatementSetter.class);
        verify(jdbc).batchUpdate(contains("INSERT INTO code_chunks"), eq(embedded), eq(200), setter.capture());
        PreparedStatement ps = mock(PreparedStatement.class);
        setter.getValue().setValues(ps, ec);
        verify(ps).setString(8, saved);
        verify(ps).setString(9, ChunkEmbedder.sha256(sent.get(0)));
        verify(ps).setInt(6, 10);
        verify(ps).setInt(7, 15);
    }

    @Test
    void aPrivateKeyBlockIsMaskedLineByLineKeepingTheLineCount() {
        String original = String.join("\n",
                "-----BEGIN RSA PRIVATE KEY-----",
                "MIIEowIBAAKCAQEA1234567890abcdef",
                "ZZZZ0987654321",
                "-----END RSA PRIVATE KEY-----",
                "after");
        List<String> sent = stubEmbeddings();

        EmbeddedChunk ec = embedder.embedAll(List.of(
                new CodeChunk("docs/setup.md", "markdown", "DOC", null, 1, 5, original))).get(0);

        assertThat(ec.chunk().content()).doesNotContain("MIIEowIBAAKCAQEA").doesNotContain("ZZZZ0987654321")
                .endsWith("after");
        assertThat(ChunkEmbedder.lineCount(ec.chunk().content())).isEqualTo(5);
        assertThat(sent.get(0)).doesNotContain("MIIEowIBAAKCAQEA");
    }

    @Test
    void aChunkWithoutSecretsIsPassedThroughUnchanged() {
        CodeChunk plain = new CodeChunk("src/A.java", "java", "METHOD", "A.m", 3, 9, "void m() { return; }");
        List<String> sent = stubEmbeddings();

        EmbeddedChunk ec = embedder.embedAll(List.of(plain)).get(0);

        assertThat(ec.chunk()).isSameAs(plain);
        assertThat(sent.get(0)).isEqualTo(plain.embeddingText());
        assertThat(ec.contentHash()).isEqualTo(ChunkEmbedder.sha256(plain.embeddingText()));
    }

    @Test
    void placeholdersAreNotMasked() {
        CodeChunk c = new CodeChunk("application.yml", "yaml", "CONFIG", null, 1, 2,
                "spring:\n  password: ${DB_PASSWORD}");
        stubEmbeddings();

        assertThat(embedder.embedAll(List.of(c)).get(0).chunk().content()).contains("${DB_PASSWORD}");
    }

    @Test
    void maskedFallbackKeepsLinesWhenMaskingWouldChangeTheLineCount() {
        // Defensive path (no SecretScanner rule changes line counts today): checked directly.
        assertThat(ChunkEmbedder.lineCount("a\nb\r\nc")).isEqualTo(3);
        CodeChunk c = new CodeChunk("x.yml", "yaml", "CONFIG", null, 1, 1, "token: abcdefgh12345678");
        assertThat(ChunkEmbedder.masked(c).content()).isEqualTo("token: ****");
    }
}
