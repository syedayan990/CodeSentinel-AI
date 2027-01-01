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
import java.util.Set;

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
        // an overview keeps its own excerpts: no callee lookup
        verify(jdbc, never()).query(eq(HybridRetriever.CALLEE_SQL),
                any(org.springframework.jdbc.core.PreparedStatementSetter.class), any(RowMapper.class));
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

    @Test
    void aLibraryOverviewShowsItsPackageModulesAndNoHousekeepingThemeOrTestTypes() {
        List<RankedRow> rows = List.of(
                row(1, "README.md", null, "DOC", "# Requests", 1),
                row(2, ".github/SECURITY.md", null, "DOC", "# Security", 1),
                row(3, "docs/_themes/flask_theme_support.py", "FlaskyStyle", "TYPE", "CLASS FlaskyStyle", 5),
                row(4, "src/requests/sessions.py", "Session", "TYPE", "CLASS Session", 5),
                row(5, "src/requests/models.py", "Response", "TYPE", "CLASS Response", 5),
                row(6, "tests/test_requests.py", "TestRequests", "TYPE", "CLASS TestRequests", 5),
                row(7, "pyproject.toml", null, "CONFIG", "[project]\nname = \"requests\"", 6));

        assertThat(HybridRetriever.pickOverview(rows, 10)).extracting(RetrievedChunk::filePath)
                .containsExactly("README.md", "pyproject.toml", "src/requests/sessions.py");
        assertThat(HybridRetriever.isStructure("src/requests/api.py")).isTrue();
        assertThat(HybridRetriever.isStructure("examples/app.py")).isFalse();
    }

    @Test
    void aScriptsTableNamesTheCommandFunction() {
        assertThat(HybridRetriever.scriptTarget("""
                [project]
                name = "tool"

                [project.scripts]
                tool = "tool.cli:main"  # the command
                """)).isEqualTo("tool.cli:main");
        assertThat(HybridRetriever.scriptTarget("[tool.poetry.scripts]\nserve = 'app.server:run'\n"))
                .isEqualTo("app.server:run");
        assertThat(HybridRetriever.scriptTarget("[project.urls]\nhome = \"docs.site:page\"\n")).isNull();
        assertThat(HybridRetriever.scriptTarget("[project]\nname = \"requests\"\n")).isNull();
        assertThat(HybridRetriever.scriptTarget(null)).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void theScriptTargetBeatsEveryOtherEntryPoint() {
        when(repoMap.build(USER, REPO)).thenReturn(Optional.empty());
        overviewRows(
                row(1, "pyproject.toml", null, "CONFIG", "[project.scripts]\ntool = \"tool.cli:main\"", 6),
                row(2, "main.py", null, "LINES", "if __name__ == '__main__':\n    run()", 7));
        when(jdbc.query(eq(HybridRetriever.SCRIPT_ENTRY_SQL), any(RowMapper.class), eq(REPO), eq(USER),
                eq("/tool/cli.py"), eq("/tool/cli.py"), eq("/tool/cli/__init__.py"), eq("/tool/cli/__init__.py"),
                eq("main")))
                .thenReturn((List) List.of(c(9, "src/tool/cli.py", "main", "METHOD", 4, 9, "def main():")));

        assertThat(retriever.overviewPieces(USER, REPO)).extracting(s -> s.chunk().filePath())
                .containsExactly("src/tool/cli.py", "pyproject.toml");
    }

    @Test
    void aFunctionNamesTheCallsThatCouldBeItsOwnFilesFunctions() {
        RetrievedChunk get = c(1, "src/requests/api.py", "get", "METHOD", 62, 73,
                "def get(url, params=None, **kwargs):\n    return request(\"get\", url, params=params, **kwargs)");
        assertThat(HybridRetriever.calleeNames(get)).containsExactly("request");

        RetrievedChunk java = c(2, "src/Owner.java", "OwnerController.list", "METHOD", 1, 9,
                "if (ok) { return owners.findAll(); }\nvalidate(x);\nthis.record();\nlist();");
        assertThat(HybridRetriever.calleeNames(java)).containsExactly(
                "validate", "OwnerController.validate", "OwnerController.record");
    }

    @SuppressWarnings("unchecked")
    private void calleesFound(RetrievedChunk... callees) {
        when(jdbc.query(eq(HybridRetriever.CALLEE_SQL),
                any(org.springframework.jdbc.core.PreparedStatementSetter.class), any(RowMapper.class)))
                .thenReturn((List) List.of(callees));
    }

    private static ScoredChunk s(RetrievedChunk chunk) {
        return new ScoredChunk(chunk, 0.01, 0.3, null);
    }

    @Test
    void aSelectedFunctionBringsItsSameFileCalleeRightAfterIt() {
        RetrievedChunk get = c(1, "src/requests/api.py", "get", "METHOD", 62, 73, "return request(\"get\", url)");
        RetrievedChunk request = c(2, "src/requests/api.py", "request", "METHOD", 14, 59, "def request(method, url):");
        calleesFound(request);

        List<ScoredChunk> out = retriever.withCallees(List.of(s(get), s(c(3, "README.md", null, "DOC", 1, 5, "#"))),
                Set.of(), 12, USER, REPO);

        assertThat(out).extracting(x -> x.chunk().id()).containsExactly(1L, 2L, 3L);
    }

    @Test
    void aFullListGivesUpItsLowestUnpinnedExcerptButNeverAPinnedOneAndAtMostTwoCalleesAreAdded() {
        RetrievedChunk get = c(1, "api.py", "get", "METHOD", 1, 3, "return request(a) or send(b) or prepare(c)");
        calleesFound(c(11, "api.py", "request", "METHOD", 5, 9, "x"), c(12, "api.py", "send", "METHOD", 10, 12, "y"),
                c(13, "api.py", "prepare", "METHOD", 13, 15, "z"));
        List<ScoredChunk> full = List.of(s(get), s(c(2, "a.py", null, "LINES", 1, 5, "a")),
                s(c(3, "b.py", null, "LINES", 1, 5, "b")), s(c(4, "c.py", null, "LINES", 1, 5, "c")));

        assertThat(retriever.withCallees(full, Set.of(), 4, USER, REPO)).extracting(x -> x.chunk().id())
                .containsExactly(1L, 11L, 12L, 2L);                  // callees keep the order they were found in
        assertThat(retriever.withCallees(full, Set.of(2L, 3L, 4L), 4, USER, REPO)).extracting(x -> x.chunk().id())
                .containsExactly(1L, 2L, 3L, 4L);
    }

    @Test
    void aCalleeAlreadySelectedIsNotAddedAgain() {
        RetrievedChunk get = c(1, "api.py", "get", "METHOD", 1, 3, "return request(a)");
        RetrievedChunk request = c(2, "api.py", "request", "METHOD", 5, 9, "def request(m, u):");
        calleesFound(request);

        assertThat(retriever.withCallees(List.of(s(get), s(request)), Set.of(), 12, USER, REPO))
                .extracting(x -> x.chunk().id()).containsExactly(1L, 2L);
    }

    @Test
    void aReturnedCallComesBeforeTheCallsMadeOnTheWay() {
        RetrievedChunk send = c(1, "lib/response.js", "res.send", "METHOD", 111, 170, """
                res.send = function send(body) {
                  if (!this.get('Content-Type')) {
                    this.type('html');
                  }
                  if (typeof chunk === 'object') {
                    return this.json(chunk);
                  }
                  this.end(chunk, encoding);
                };""");

        assertThat(HybridRetriever.calleeNames(send)).startsWith("res.json").contains("res.get", "res.type");
    }

    @Test
    void theSendExcerptBringsJsonAlthoughGetAndTypeAreAlsoInItsFile() {
        RetrievedChunk send = c(1, "lib/response.js", "res.send", "METHOD", 111, 170,
                "if (!this.get('Content-Type')) { this.type('html'); }\nreturn this.json(chunk);");
        // the query keeps the order of the names it was given: the returned call first
        calleesFound(c(2, "lib/response.js", "res.json", "METHOD", 240, 260, "res.json = function json(obj) {"),
                c(3, "lib/response.js", "res.get", "METHOD", 700, 702, "res.get = function(field) {"));

        assertThat(retriever.withCallees(List.of(s(send)), Set.of(), 12, USER, REPO))
                .extracting(x -> x.chunk().symbolName()).startsWith("res.send", "res.json");
    }
}
