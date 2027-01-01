package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.rag.CandidateFusion.Scored;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A LIST / LOOKUP / GENERAL question that names a file gets that whole file, in line order. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class NamedFileExcerptTest {

    private static final long USER = 7L;
    private static final long REPO = 10L;
    private static final String SHA = RagTestFixtures.SHA;
    private static final String COMPOSE = "deploy/compose.yaml";

    @Mock private JdbcTemplate jdbc;
    @Mock private RepoMapBuilder repoMap;

    private final RagProperties props = new RagProperties(40, 30, 12, 60, 0.8, 36000);
    private HybridRetriever retriever;

    @BeforeEach
    void setUp() {
        retriever = new HybridRetriever(jdbc, new KeywordQueryBuilder(), props, repoMap);
    }

    /** Line n of the file: "  service-n:" so every line is distinct. */
    private static String lines(int from, int to) {
        return String.join("\n", IntStream.rangeClosed(from, to).mapToObj(n -> "  service-" + n + ":").toList());
    }

    private static RetrievedChunk window(long id, int from, int to) {
        return new RetrievedChunk(id, COMPOSE, null, "CONFIG", from, to, lines(from, to), SHA);
    }

    private static ScoredChunk other(long id) {
        return new ScoredChunk(new RetrievedChunk(id, "src/main/java/a/F" + id + ".java", "F" + id + ".m", "METHOD", 1, 3,
                "void m" + id + "() {}", SHA), 0.5, 0.3, 1.0);
    }

    @SuppressWarnings("unchecked")
    private void fileRows(RetrievedChunk... rows) {
        when(jdbc.query(eq(NamedFileExcerpt.SQL), any(RowMapper.class), eq(REPO), eq(USER), eq("compose.yaml"),
                eq("%/compose.yaml"), anyInt())).thenReturn((List) List.of(rows));
    }

    @SuppressWarnings("unchecked")
    private void vectorHits(Scored... hits) {
        when(jdbc.query(contains("embedding <=>"), any(RowMapper.class), any(), any(), any(), any(), any()))
                .thenReturn((List) List.of(hits));
    }

    private static float[] vector() {
        float[] v = new float[1536];
        Arrays.fill(v, 0.01f);
        return v;
    }

    @Test
    void a300LineComposeFileInFourWindowsIsSentWholeForAListQuestion() {
        String question = "kaunse services compose.yaml me hain?";
        assertThat(QuestionIntent.type(question)).isEqualTo(QuestionIntent.Type.LIST);
        fileRows(window(1, 1, 80), window(2, 81, 160), window(3, 161, 240), window(4, 241, 300));
        // retrieval found one compose window and four other excerpts
        vectorHits(new Scored(window(2, 81, 160), 0.2), new Scored(other(21).chunk(), 0.3),
                new Scored(other(22).chunk(), 0.4), new Scored(other(23).chunk(), 0.5), new Scored(other(24).chunk(), 0.6));

        RetrievalResult rr = retriever.retrieve(USER, REPO, question, vector());

        RetrievedChunk first = rr.chunks().get(0).chunk();
        assertThat(first.filePath()).isEqualTo(COMPOSE);
        assertThat(first.startLine()).isEqualTo(1);
        assertThat(first.endLine()).isEqualTo(300);
        assertThat(first.content()).isEqualTo(lines(1, 300));                 // every line, once, in order
        assertThat(NamedFileExcerpt.missingLines(first)).isNull();
        assertThat(rr.chunks()).hasSize(5).filteredOn(c -> c.chunk().filePath().equals(COMPOSE)).hasSize(1);

        PromptBuilder.BuiltPrompt p = new PromptBuilder(props).build(question, rr.chunks(), ConversationHistory.EMPTY,
                QuestionIntent.Type.LIST);
        assertThat(p.user()).contains("file=\"deploy/compose.yaml\" lines=\"1-300\"").doesNotContain("missing_lines")
                .contains("service-1:", "service-150:", "service-300:");
        assertThat(p.included()).hasSize(5);
    }

    @Test
    void overlappingWindowsDoNotRepeatLines() {
        fileRows(window(1, 1, 80), window(2, 71, 150));
        List<ScoredChunk> out = NamedFileExcerpt.complete(jdbc, USER, REPO, "what is in compose.yaml",
                List.of(other(21), other(22), other(23), other(24)), 36000, 12);
        assertThat(out.get(0).chunk().content()).isEqualTo(lines(1, 150));
        assertThat(out.get(0).chunk().endLine()).isEqualTo(150);
        assertThat(out).hasSize(5);
    }

    @Test
    void aFileTooLargeForTheBudgetSaysWhichLinesAreMissingAndKeepsFourOtherExcerpts() {
        List<RetrievedChunk> windows = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            windows.add(window(100 + i, i * 80 + 1, i * 80 + 80));                 // 3,200 lines
        }
        fileRows(windows.toArray(RetrievedChunk[]::new));
        List<ScoredChunk> others = List.of(other(21), other(22), other(23), other(24), other(25));
        List<ScoredChunk> out = NamedFileExcerpt.complete(jdbc, USER, REPO, "kaunse services compose.yaml me hain?",
                others, 36000, 12);

        RetrievedChunk first = out.get(0).chunk();
        String missing = NamedFileExcerpt.missingLines(first);
        assertThat(missing).isEqualTo((first.endLine() + 1) + "-3200");
        assertThat(out).hasSize(6);                                            // all five others kept

        PromptBuilder.BuiltPrompt p = new PromptBuilder(props).build("kaunse services compose.yaml me hain?", out,
                ConversationHistory.EMPTY, QuestionIntent.Type.LIST);
        assertThat(p.user()).contains("missing_lines=\"" + missing + "\"");
        assertThat(p.included()).as("the named file and at least four others fit").hasSizeGreaterThanOrEqualTo(5);
        assertThat(p.user()).doesNotContain("truncated=\"true\"");
    }

    @Test
    void onlyListLookupAndGeneralQuestionsGetTheWholeFile() {
        fileRows(window(1, 1, 80));
        vectorHits(new Scored(other(21).chunk(), 0.3));
        retriever.retrieve(USER, REPO, "why is compose.yaml needed?", vector());          // WHY
        retriever.retrieve(USER, REPO, "how does compose.yaml work?", vector());   // FLOW
        verify(jdbc, never()).query(eq(NamedFileExcerpt.SQL), any(RowMapper.class), anyLong(), anyLong(), anyString(),
                anyString(), anyInt());

        retriever.retrieve(USER, REPO, "kafka kahan configure hai compose.yaml me?", vector()); // LOOKUP
        verify(jdbc).query(eq(NamedFileExcerpt.SQL), any(RowMapper.class), eq(REPO), eq(USER), eq("compose.yaml"),
                eq("%/compose.yaml"), anyInt());
    }

    @Test
    void theRetrievedFileWinsOverAnotherWithTheSameNameOtherwiseTheShallowestOne() {
        RetrievedChunk deep = new RetrievedChunk(1, "a/b/pom.xml", null, "CONFIG", 1, 2, "<deep/>", SHA);
        RetrievedChunk root = new RetrievedChunk(2, "pom.xml", null, "CONFIG", 1, 2, "<root/>", SHA);
        when(jdbc.query(eq(NamedFileExcerpt.SQL), any(RowMapper.class), eq(REPO), eq(USER), eq("pom.xml"),
                eq("%/pom.xml"), anyInt())).thenReturn((List) List.of(deep, root));

        List<ScoredChunk> none = NamedFileExcerpt.complete(jdbc, USER, REPO, "what is in pom.xml", List.of(other(21)), 36000, 12);
        assertThat(none.get(0).chunk().filePath()).isEqualTo("pom.xml");
        List<ScoredChunk> retrieved = NamedFileExcerpt.complete(jdbc, USER, REPO, "what is in pom.xml",
                List.of(new ScoredChunk(deep, 0.1, 0.1, 1.0), other(21)), 36000, 12);
        assertThat(retrieved.get(0).chunk().filePath()).isEqualTo("a/b/pom.xml");
    }

    @Test
    void fileNamesAreRecognised() {
        assertThat(NamedFileExcerpt.nameIn("kaunse services compose.yaml me hain?")).contains("compose.yaml");
        assertThat(NamedFileExcerpt.nameIn("what is in Application.YML")).contains("application.yml");
        assertThat(NamedFileExcerpt.nameIn("check the Dockerfile")).contains("dockerfile");
        assertThat(NamedFileExcerpt.nameIn("list the deps in pom.xml, please")).contains("pom.xml");
        assertThat(NamedFileExcerpt.nameIn("how does OrderService work")).isEqualTo(Optional.empty());
        assertThat(NamedFileExcerpt.nameIn("version 1.2.3 of it")).isEqualTo(Optional.empty());
    }

    @Test
    void anUnknownFileLeavesTheSelectionUnchanged() {
        List<ScoredChunk> selected = List.of(other(21));
        assertThat(NamedFileExcerpt.complete(jdbc, USER, REPO, "what is in missing.yaml", selected, 36000, 12))
                .isSameAs(selected);
    }

    @Test
    void goModAndModuleScriptsCanBeNamedInAQuestion() {
        assertThat(NamedFileExcerpt.nameIn("what is in go.mod?")).contains("go.mod");
        assertThat(NamedFileExcerpt.nameIn("explain server.mjs")).contains("server.mjs");
        assertThat(NamedFileExcerpt.nameIn("what does build.cjs do")).contains("build.cjs");
        assertThat(NamedFileExcerpt.nameIn("what does pyproject.toml declare")).contains("pyproject.toml");
    }
}
