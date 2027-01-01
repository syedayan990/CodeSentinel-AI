package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.optimize.ParallelRetrieval;
import io.github.syedayan990.codesentinel.rag.CandidateFusion.Scored;
import io.github.syedayan990.codesentinel.rag.HybridRetriever.RankedRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Answer-policy fix issues 3 and 4 inside the real {@link HybridRetriever}: overview retrieval (map first, key
 * excerpts, then fused hits) and the post-fusion selection shared by both retrieval paths. Mocked JDBC and map
 * builder; no database.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class HybridRetrieverOverviewTest {

    private static final long USER = 7L;
    private static final long REPO = 10L;
    private static final String SHA = RagTestFixtures.SHA;

    @Mock private JdbcTemplate jdbc;
    @Mock private RepoMapBuilder repoMap;

    private HybridRetriever retriever;

    @BeforeEach
    void setUp() {
        retriever = new HybridRetriever(jdbc, new KeywordQueryBuilder(),
                new RagProperties(40, 30, 12, 60, 0.8, 36000), repoMap);
    }

    private static float[] vector() {
        float[] v = new float[1536];
        Arrays.fill(v, 0.01f);
        return v;
    }

    private static RetrievedChunk c(long id, String path, String symbol, String type, int start, int end, String content) {
        return new RetrievedChunk(id, path, symbol, type, start, end, content, SHA);
    }

    @SuppressWarnings("unchecked")
    private void vectorHits(Scored... hits) {
        when(jdbc.query(contains("embedding <=>"), any(RowMapper.class), any(), any(), any(), any(), any()))
                .thenReturn((List) List.of(hits));
    }

    @SuppressWarnings("unchecked")
    private void overviewRows(RankedRow... rows) {
        when(jdbc.query(eq(HybridRetriever.OVERVIEW_SQL), any(RowMapper.class), eq(REPO), eq(USER), anyInt()))
                .thenReturn((List) List.of(rows));
    }

    private static List<Long> ids(RetrievalResult rr) {
        return rr.chunks().stream().map(s -> s.chunk().id()).toList();
    }

    @Test
    void anOverviewQuestionGetsTheMapFirstThenKeyExcerptsThenFusedHits() {
        when(repoMap.build(USER, REPO)).thenReturn(Optional.of(RepoMapBuilder.scored(
                "Repository map\npackage a\n  CLASS App @SpringBootApplication")));
        overviewRows(
                new RankedRow(c(11, "README.md", null, "DOC", 1, 5, "# App\nDoes things."), 1),
                new RankedRow(c(12, "README.md", null, "DOC", 7, 9, "## Setup\nRun it."), 1),
                new RankedRow(c(13, "src/main/java/a/App.java", "App", "TYPE", 3, 4,
                        "CLASS App\nAnnotations: @SpringBootApplication"), 2),
                new RankedRow(c(14, "pom.xml", null, "CONFIG", 1, 80, "<project/>"), 3),
                new RankedRow(c(15, "src/main/resources/application.yml", null, "CONFIG", 1, 20,
                        "spring:\n  datasource:\n    url: jdbc:postgresql://db/x"), 4),
                new RankedRow(c(16, "src/main/java/a/model/Owner.java", "Owner", "TYPE", 1, 2, "CLASS Owner"), 5),
                new RankedRow(c(17, "src/main/java/a/web/OwnerController.java", "OwnerController", "TYPE", 1, 3,
                        "CLASS OwnerController\nAnnotations: @RestController"), 5),
                new RankedRow(c(18, "src/main/java/a/svc/OwnerService.java", "OwnerService", "TYPE", 1, 3,
                        "CLASS OwnerService\nAnnotations: @Service"), 5));
        vectorHits(
                new Scored(c(21, "src/main/java/a/F1.java", "F1.a", "METHOD", 1, 3, "a\nb\nc"), 0.5),
                new Scored(c(22, "src/main/java/a/F2.java", "F2.a", "METHOD", 1, 3, "a\nb\nc"), 0.6),
                new Scored(c(23, "src/main/java/a/F3.java", "F3.a", "METHOD", 1, 3, "a\nb\nc"), 0.7),
                new Scored(c(24, "src/main/java/a/F4.java", "F4.a", "METHOD", 1, 3, "a\nb\nc"), 0.8),
                new Scored(c(25, "src/main/java/a/F5.java", "F5.a", "METHOD", 1, 3, "a\nb\nc"), 0.9));

        RetrievalResult rr = retriever.retrieve(USER, REPO, "explain this repo", vector());

        // An overview gets app.rag.overview-final-top-k (16) excerpts: the map + up to 10 overview pieces
        // (two thirds of 16) + the fused hits; here all 8 overview rows and all 5 fused hits fit (14 of 16)
        assertThat(ids(rr)).containsExactly(RepoMapBuilder.MAP_ID,
                11L,        // README, first section
                13L,        // @SpringBootApplication
                14L,        // pom.xml
                15L,        // application.yml
                17L, 18L, 16L,  // one type per package: controller, service, other
                12L,        // README, second section (there is room for it now)
                21L, 22L, 23L, 24L, 25L);
        assertThat(rr.chunks().get(0).chunk().chunkType()).isEqualTo("REPO_MAP");
        assertThat(rr.vectorHits()).isEqualTo(5);
        assertThat(rr.bestDistance()).isEqualTo(0.5);
    }

    @Test
    void aRewriteThatIsNoLongerAnOverviewStillGetsTheMapBecauseTheOriginalQuestionIsOne() {
        // Overview = original question OR retrieval text, on both retrieval paths
        assertThat(QuestionIntent.isOverview("project purpose main components")).as("the rewrite alone").isFalse();
        assertThat(QuestionIntent.isOverview("project kya karta hai")).isTrue();
        when(repoMap.build(USER, REPO)).thenReturn(Optional.of(RepoMapBuilder.scored("Repository map\npackage a")));
        vectorHits(new Scored(c(21, "src/main/java/a/F1.java", "F1.a", "METHOD", 1, 3, "a\nb\nc"), 1.4));

        RetrievalResult serial = retriever.retrieve(USER, REPO, "project purpose main components", vector(),
                "project kya karta hai");
        RetrievalResult parallel = retriever.retrieveWithLexical(USER, REPO, vector(), retriever.awaitLexical(
                retriever.startLexical(new ParallelRetrieval(2), USER, REPO, "project purpose main components",
                        "project kya karta hai")));

        assertThat(ids(serial).get(0)).isEqualTo(RepoMapBuilder.MAP_ID);
        assertThat(ids(parallel)).isEqualTo(ids(serial));
        assertThat(HybridRetriever.isOverview("project kya karta hai", "project purpose main components")).isTrue();
        assertThat(HybridRetriever.isOverview("How are refunds processed?", "refund processing")).isFalse();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "what is in this repo", "What's inside the project?", "what does this repo contain",
            "what does the codebase include", "is repo me kya hai?", "iss project mein kya kya hai",
            "isme kya hai", "ye app me kya hai"})
    void wholeRepositoryWordingNowGetsTheMapOnBothRetrievalPaths(String question) {
        // These are overview questions for retrieval too, not only for the answer shape
        when(repoMap.build(USER, REPO)).thenReturn(Optional.of(RepoMapBuilder.scored("Repository map\npackage a")));
        vectorHits(new Scored(c(21, "src/main/java/a/F1.java", "F1.a", "METHOD", 1, 3, "a\nb\nc"), 0.5));

        RetrievalResult serial = retriever.retrieve(USER, REPO, question, vector());
        RetrievalResult parallel = retriever.retrieveWithLexical(USER, REPO, vector(), retriever.awaitLexical(
                retriever.startLexical(new ParallelRetrieval(2), USER, REPO, question, question)));

        assertThat(ids(serial).get(0)).as(question).isEqualTo(RepoMapBuilder.MAP_ID);
        assertThat(ids(parallel)).isEqualTo(ids(serial));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "what is in the OrderService class", "what does validateToken contain",
            "is file me kya hai: SecurityConfig.java"})
    void specificWholeLookingQuestionsStillNeverBuildTheMap(String question) {
        vectorHits(new Scored(c(21, "src/A.java", "A.a", "METHOD", 1, 3, "a\nb\nc"), 0.3));

        retriever.retrieve(USER, REPO, question, vector());

        verify(repoMap, never()).build(anyLong(), anyLong());
    }

    @Test
    void aSpecificQuestionNeverBuildsTheMapOrRunsTheOverviewQuery() {
        vectorHits(new Scored(c(21, "src/A.java", "A.a", "METHOD", 1, 3, "a\nb\nc"), 0.3));

        retriever.retrieve(USER, REPO, "how does PetValidator validate?", vector());

        verify(repoMap, never()).build(anyLong(), anyLong());
        verify(jdbc, never()).query(eq(HybridRetriever.OVERVIEW_SQL), any(RowMapper.class), any(), any(), any());
    }

    @Test
    void bothRetrievalPathsShareMergingAndThePerFileCap() {
        vectorHits(
                new Scored(c(1, "src/A.java", "A.a", "METHOD", 1, 3, "a\nb\nc"), 0.2),
                new Scored(c(2, "src/A.java", "A.a", "METHOD", 3, 5, "c\nd\ne"), 0.21),   // overlaps 1: merged
                new Scored(c(3, "src/A.java", "A.b", "METHOD", 10, 12, "x\ny\nz"), 0.22),
                new Scored(c(4, "src/A.java", "A.c", "METHOD", 20, 22, "x\ny\nz"), 0.23),  // third excerpt of A: capped
                new Scored(c(5, "src/B.java", "B.a", "METHOD", 1, 3, "a\nb\nc"), 0.24));
        String question = "how are refunds processed?";

        RetrievalResult serial = retriever.retrieve(USER, REPO, question, vector());
        RetrievalResult parallel = retriever.retrieveWithLexical(USER, REPO, vector(),
                retriever.awaitLexical(retriever.startLexical(new ParallelRetrieval(2), USER, REPO, question)));

        assertThat(ids(serial)).containsExactly(1L, 3L, 5L);
        assertThat(ids(parallel)).isEqualTo(ids(serial));
        RetrievedChunk merged = serial.chunks().get(0).chunk();
        assertThat(merged.startLine()).isEqualTo(1);
        assertThat(merged.endLine()).isEqualTo(5);
        assertThat(merged.content()).isEqualTo("a\nb\nc\nd\ne");
    }

    @Test
    void pickOverviewOrdersAndLimits() {
        List<RankedRow> rows = List.of(
                new RankedRow(c(11, "README.md", null, "DOC", 1, 5, "#"), 1),
                new RankedRow(c(19, "docs/README.md", null, "DOC", 1, 5, "#"), 1),     // a second README file: ignored
                new RankedRow(c(12, "README.md", null, "DOC", 6, 9, "#"), 1),
                new RankedRow(c(14, "pom.xml", null, "CONFIG", 1, 80, "<p/>"), 3),
                new RankedRow(c(20, "sub/pom.xml", null, "CONFIG", 1, 80, "<p/>"), 3), // only the first build file
                new RankedRow(c(16, "src/main/java/a/m/X.java", "X", "TYPE", 1, 1, "CLASS X"), 5),
                new RankedRow(c(26, "src/main/java/a/m/Y.java", "Y", "TYPE", 1, 1, "@Service"), 5)); // same package, better

        assertThat(HybridRetriever.pickOverview(rows, 10)).extracting(RetrievedChunk::id)
                .containsExactly(11L, 14L, 26L, 12L);
        assertThat(HybridRetriever.pickOverview(rows, 2)).extracting(RetrievedChunk::id).containsExactly(11L, 14L);
        assertThat(HybridRetriever.pickOverview(rows, 0)).isEmpty();
        assertThat(HybridRetriever.pickOverview(List.of(), 5)).isEmpty();
    }

    @Test
    void theOverviewQueryFiltersByRepositoryAndOwner() {
        assertThat(HybridRetriever.OVERVIEW_SQL).contains("JOIN repos r ON r.id = c.repo_id")
                .contains("WHERE c.repo_id = ? AND r.user_id = ?");
    }

    private static RankedRow row(long id, String path, String symbol, String type, String content, int rank) {
        return new RankedRow(c(id, path, symbol, type, 1, 20, content), rank);
    }

    @Test
    void aPythonAppGetsItsMainGuardAndPyprojectInTheSpringPlaces() {
        List<RankedRow> rows = List.of(
                row(1, "README.md", null, "DOC", "# Shop", 1),
                row(2, "app/models.py", "Order", "TYPE", "CLASS Order", 5),
                row(3, "pyproject.toml", null, "CONFIG", "[project]\nname = \"shop\"\ndependencies = [\"fastapi\"]", 6),
                row(4, "requirements.txt", null, "CONFIG", "fastapi", 6),
                row(5, "app/main.py", null, "LINES", "if __name__ == \"__main__\":\n    run()", 7));

        assertThat(HybridRetriever.pickOverview(rows, 10)).extracting(RetrievedChunk::filePath)
                .containsExactly("README.md", "app/main.py", "pyproject.toml", "app/models.py");
    }

    @Test
    void aNodeAppGetsItsServerAndPackageJson() {
        List<RankedRow> rows = List.of(
                row(1, "package.json", null, "CONFIG", "{\"name\": \"shop\", \"dependencies\": {\"express\": \"4\"}}",
                        6),
                row(2, "src/server.ts", null, "LINES", "app.listen(3000);", 7),
                row(3, "src/components/index.ts", null, "LINES", "export * from './Button';", 7));

        assertThat(HybridRetriever.pickOverview(rows, 10)).extracting(RetrievedChunk::filePath)
                .containsExactly("src/server.ts", "package.json");
    }

    @Test
    void aGoModuleGetsItsMainAndGoMod() {
        List<RankedRow> rows = List.of(
                row(1, "go.mod", null, "CONFIG", "module example.com/shop\n\ngo 1.22", 6),
                row(2, "cmd/app/main.go", "main", "METHOD", "func main() {", 7),
                row(3, "internal/server/server.go", "Server", "TYPE", "STRUCT Server", 5));

        assertThat(HybridRetriever.pickOverview(rows, 10)).extracting(RetrievedChunk::filePath)
                .containsExactly("cmd/app/main.go", "go.mod", "internal/server/server.go");
    }

    @Test
    void aSpringAppKeepsItsApplicationClassAndBuildFileNextToOtherLanguages() {
        List<RankedRow> rows = List.of(
                row(1, "src/main/java/a/App.java", "App", "TYPE", "@SpringBootApplication", 2),
                row(2, "pom.xml", null, "CONFIG", "<project/>", 3),
                row(3, "frontend/package.json", null, "CONFIG", "{}", 6),
                row(4, "tools/main.py", null, "LINES", "if __name__ == '__main__':", 7));

        assertThat(HybridRetriever.pickOverview(rows, 10)).extracting(RetrievedChunk::filePath)
                .containsExactly("src/main/java/a/App.java", "pom.xml");
    }

    @Test
    void everyEntryPointSignalIsTiedToItsLanguageAndContentSignalsComeFirst() {
        String sql = HybridRetriever.OVERVIEW_SQL;

        // a Python or JavaScript main() is not Go's entry point
        assertThat(sql).contains("(c.language = 'go' AND c.chunk_type = 'METHOD' AND c.symbol_name = 'main')")
                .contains("OR (c.language = 'python'\n").contains("OR (c.language IN ('javascript', 'typescript')\n")
                .contains("((c.language = 'python'\n");
        // content signals before file names, then the shallowest path; types last, past every key excerpt
        assertThat(sql).contains("THEN 0 ELSE 1 END AS entry_order")
                .contains("ORDER BY x.overview_rank = 5, x.overview_rank, x.entry_order,")
                .doesNotContain("{entryContent}").doesNotContain("{entryName}");
        // Java keeps its own ranks exactly
        assertThat(sql).contains("WHEN c.chunk_type = 'TYPE' AND c.content LIKE '%@SpringBootApplication%' THEN 2")
                .contains("IN ('pom.xml', 'build.gradle', 'build.gradle.kts') THEN 3");
    }
}
