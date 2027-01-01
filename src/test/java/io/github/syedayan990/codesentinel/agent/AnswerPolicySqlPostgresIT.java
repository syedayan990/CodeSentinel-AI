package io.github.syedayan990.codesentinel.agent;

import io.github.syedayan990.codesentinel.agent.tools.IndexedCodeSearch;
import io.github.syedayan990.codesentinel.optimize.QuestionKey;
import io.github.syedayan990.codesentinel.optimize.SymbolIndexTool;
import io.github.syedayan990.codesentinel.rag.HybridRetriever;
import io.github.syedayan990.codesentinel.rag.KeywordQueryBuilder;
import io.github.syedayan990.codesentinel.rag.RagProperties;
import io.github.syedayan990.codesentinel.rag.RepoMapBuilder;
import io.github.syedayan990.codesentinel.rag.RetrievalResult;
import io.github.syedayan990.codesentinel.rag.RetrievedChunk;
import io.github.syedayan990.codesentinel.rag.ScoredChunk;
import io.github.syedayan990.codesentinel.rag.api.Citation;
import io.github.syedayan990.codesentinel.repos.Repo;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The answer-policy SQL on a REAL PostgreSQL + pgvector: V11's columns, the overview query
 * ({@code HybridRetriever.OVERVIEW_SQL} through the public {@code retrieve}), the repository map queries
 * ({@link RepoMapBuilder}), and the TYPE-extent subqueries of {@link SymbolIndexTool} and {@link IndexedCodeSearch}
 * (TYPE chunks are header-only since the fix, so both must report the end of the type's last member chunk).
 * Every query is also checked against the owner filter: another user's repository never contributes a row.
 *
 * <p>Opt-in and guarded exactly like the other PostgreSQL tests (helpers of {@link AgentRunsMigrationIT}, reused):
 * a single loopback host, a {@code *_migration_test} database confirmed by the server, EMPTY before Flyway runs
 * V1..V11. Never the application's database. No OpenAI, no Redis, no Spring Boot context.
 *
 * <pre>
 * .\mvnw.cmd -q test "-Dtest=AnswerPolicySqlPostgresIT" "-Dsurefire.failIfNoSpecifiedTests=false"
 *     "-Dcodesentinel.migration.test.url=jdbc:postgresql://localhost:5432/answer_policy_migration_test"
 *     "-Dcodesentinel.migration.test.user=postgres"
 * (password, if any, in the CODESENTINEL_MIGRATION_TEST_PASSWORD environment variable)
 * </pre>
 */
@EnabledIfSystemProperty(named = AgentRunsMigrationIT.URL_PROPERTY, matches = "(?s).*")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AnswerPolicySqlPostgresIT {

    private static final String NON_EMPTY_PROBE = """
            SELECT
              (SELECT count(*) FROM pg_namespace
                WHERE nspname NOT LIKE 'pg\\_%' AND nspname NOT IN ('information_schema', 'public'))   AS schemas,
              (SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname NOT LIKE 'pg\\_%' AND n.nspname <> 'information_schema')              AS relations,
              (SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                WHERE n.nspname NOT LIKE 'pg\\_%' AND n.nspname <> 'information_schema')              AS functions,
              (SELECT count(*) FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace
                WHERE n.nspname NOT LIKE 'pg\\_%' AND n.nspname <> 'information_schema')              AS types,
              (SELECT count(*) FROM pg_extension WHERE extname <> 'plpgsql')                          AS extensions
            """;

    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
    private static final String OLD_SHA = "fedcba9876543210fedcba9876543210fedcba98";
    private static final String OVERVIEW_QUESTION = "explain this repo";

    private final AtomicLong ids = new AtomicLong(50_000);
    private JdbcTemplate jdbc;
    private MigrateResult migration;
    private HybridRetriever retriever;
    private RepoMapBuilder repoMap;
    private SymbolIndexTool symbols;
    private IndexedCodeSearch search;

    @BeforeAll
    void verifyTargetAndMigrate() throws Exception {
        String url = System.getProperty(AgentRunsMigrationIT.URL_PROPERTY);
        AgentRunsMigrationIT.TestDatabase target = AgentRunsMigrationIT.validateUrl(url);   // before any connection
        String user = AgentRunsMigrationIT.requireUser(System.getProperty(AgentRunsMigrationIT.USER_PROPERTY));
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url);
        dataSource.setConnectionProperties(AgentRunsMigrationIT.connectionProperties(user,
                System.getenv(AgentRunsMigrationIT.PASSWORD_ENV)));
        try (Connection probe = dataSource.getConnection()) {
            try (Statement s = probe.createStatement(); ResultSet rs = s.executeQuery(
                    "SELECT current_database(), host(inet_server_addr()), inet_server_port()")) {
                rs.next();
                AgentRunsMigrationIT.verifyServer(target, rs.getString(1), rs.getString(2), (Integer) rs.getObject(3));
            }
            try (Statement s = probe.createStatement(); ResultSet rs = s.executeQuery(NON_EMPTY_PROBE)) {
                rs.next();
                for (String kind : new String[]{"schemas", "relations", "functions", "types", "extensions"}) {
                    if (rs.getLong(kind) != 0) {
                        throw new IllegalStateException("Refusing migration test target: database '"
                                + target.database() + "' is not empty (" + kind + ")");
                    }
                }
            }
        }
        migration = Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .cleanDisabled(true).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        repoMap = new RepoMapBuilder(jdbc);
        retriever = new HybridRetriever(jdbc, new KeywordQueryBuilder(), new RagProperties(20, 20, 12, 60, 0.8, 36000),
                repoMap);
        symbols = new SymbolIndexTool(jdbc);
        search = new IndexedCodeSearch(jdbc);
    }

    private long user() {
        long n = ids.incrementAndGet();
        return jdbc.queryForObject("INSERT INTO users (github_id, login) VALUES (?, ?) RETURNING id", Long.class,
                n, "user" + n);
    }

    private long repo(long userId) {
        long n = ids.incrementAndGet();
        return jdbc.queryForObject("""
                INSERT INTO repos (user_id, github_repo_id, full_name, default_branch, is_private, status, last_indexed_sha)
                VALUES (?, ?, ?, 'main', false, 'READY', ?) RETURNING id""", Long.class,
                userId, n, "octo/shop" + n, SHA);
    }

    private static String unit(int hot) {
        float[] v = new float[1536];
        v[hot] = 1f;
        return io.github.syedayan990.codesentinel.rag.VectorLiteral.of(v);
    }

    private static float[] unitVector(int hot) {
        float[] v = new float[1536];
        v[hot] = 1f;
        return v;
    }

    private void chunk(long repo, String path, String language, String type, String symbol, int start, int end,
                       String content, String sha) {
        long n = ids.incrementAndGet();
        jdbc.update("""
                INSERT INTO code_chunks (repo_id, file_path, language, chunk_type, symbol_name, start_line, end_line,
                                         content, content_hash, commit_sha, embedding_model, embedding)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'text-embedding-3-small', ?::vector)""",
                repo, path, language, type, symbol, start, end, content, QuestionKey.exactHash("c" + n), sha,
                unit((int) (n % 1500)));
    }

    private void symbol(long repo, String name, String kind, String parent, String path, int line) {
        jdbc.update("INSERT INTO symbols (repo_id, name, kind, parent_name, file_path, line_number) VALUES (?,?,?,?,?,?)",
                repo, name, kind, parent, path, line);
    }

    /** A small Spring Boot shop: README, application class, build file, config, a controller with header-only TYPE. */
    private void seedShop(long repo) {
        chunk(repo, "README.md", "markdown", "DOC", "README", 1, 12,
                "# Shop\nA small shop service that sells widgets.", SHA);
        chunk(repo, "src/main/java/org/shop/ShopApplication.java", "java", "TYPE", "ShopApplication", 8, 9,
                "Class: ShopApplication\nAnnotations: @SpringBootApplication\npublic class ShopApplication {", SHA);
        chunk(repo, "pom.xml", "xml", "CONFIG", null, 1, 60, "<project><artifactId>shop</artifactId></project>", SHA);
        chunk(repo, "src/main/resources/application.yml", "yaml", "CONFIG", null, 1, 20,
                "spring:\n  application:\n    name: shop", SHA);
        // header-only TYPE (lines 10-11) and two member chunks: the type really ends at line 60
        chunk(repo, "src/main/java/org/shop/web/OrderController.java", "java", "TYPE", "OrderController", 10, 11,
                "Class: OrderController\nAnnotations: @RestController @RequestMapping(\"/orders\")\n"
                        + "Members: placeOrder(OrderRequest) zebrafinch", SHA);
        chunk(repo, "src/main/java/org/shop/web/OrderController.java", "java", "METHOD", "OrderController.placeOrder",
                20, 40, "public Order placeOrder(OrderRequest r) { return orders.place(r); }", SHA);
        chunk(repo, "src/main/java/org/shop/web/OrderController.java", "java", "METHOD", "OrderController.cancel",
                42, 60, "public void cancel(long id) { orders.cancel(id); }", SHA);
        // a member chunk from an OLD commit must not stretch the IndexedCodeSearch extent (same-commit rule)
        chunk(repo, "src/main/java/org/shop/web/OrderController.java", "java", "METHOD", "OrderController.legacy",
                90, 140, "void legacy() {}", OLD_SHA);
        symbol(repo, "ShopApplication", "CLASS", null, "src/main/java/org/shop/ShopApplication.java", 8);
        symbol(repo, "OrderController", "CLASS", null, "src/main/java/org/shop/web/OrderController.java", 10);
        symbol(repo, "placeOrder", "METHOD", "OrderController", "src/main/java/org/shop/web/OrderController.java", 20);
    }

    private static Repo repoEntity(long id, long owner) {
        Repo r = new Repo(owner, 555L, "octo/shop", "main", false);
        ReflectionTestUtils.setField(r, "id", id);
        r.markReady(SHA);
        return r;
    }

    @Test
    void v11AddsTheFileCapColumnsWithSafeDefaults() {
        assertThat(migration.migrations).anyMatch(m -> "11".equals(m.version));
        List<Map<String, Object>> cols = jdbc.queryForList("""
                SELECT column_name, data_type, is_nullable, column_default
                FROM information_schema.columns
                WHERE table_name = 'index_jobs' AND column_name IN ('skipped_files', 'limit_reached')
                ORDER BY column_name""");
        assertThat(cols).hasSize(2);
        assertThat(cols.get(0)).containsEntry("column_name", "limit_reached").containsEntry("data_type", "boolean")
                .containsEntry("is_nullable", "NO");
        assertThat(String.valueOf(cols.get(0).get("column_default"))).isEqualToIgnoringCase("false");
        assertThat(cols.get(1)).containsEntry("column_name", "skipped_files").containsEntry("data_type", "integer")
                .containsEntry("is_nullable", "NO");
        assertThat(String.valueOf(cols.get(1).get("column_default"))).isEqualTo("0");

        long u = user();
        long r = repo(u);
        long job = jdbc.queryForObject("INSERT INTO index_jobs (repo_id, user_id, status) VALUES (?, ?, 'DONE') RETURNING id",
                Long.class, r, u);
        Map<String, Object> row = jdbc.queryForMap("SELECT skipped_files, limit_reached FROM index_jobs WHERE id = ?", job);
        assertThat(row).containsEntry("skipped_files", 0).containsEntry("limit_reached", false);
        jdbc.update("UPDATE index_jobs SET skipped_files = 37, limit_reached = true WHERE id = ?", job);
        row = jdbc.queryForMap("SELECT skipped_files, limit_reached FROM index_jobs WHERE id = ?", job);
        assertThat(row).containsEntry("skipped_files", 37).containsEntry("limit_reached", true);
    }

    @Test
    void v12AddsReuseCountersTheSkippedSampleAndTheReuseIndex() {
        assertThat(migration.migrations).anyMatch(m -> "12".equals(m.version));
        long u = user();
        long r = repo(u);
        long job = jdbc.queryForObject("INSERT INTO index_jobs (repo_id, user_id, status) VALUES (?, ?, 'DONE') RETURNING id",
                Long.class, r, u);
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT cardinality(skipped_sample) AS sample, skipped_binary, chunks_reused, chunks_embedded,
                       embedding_tokens
                FROM index_jobs WHERE id = ?""", job);
        assertThat(row).containsEntry("sample", 0).containsEntry("skipped_binary", 0).containsEntry("chunks_reused", 0)
                .containsEntry("chunks_embedded", 0).containsEntry("embedding_tokens", 0L);

        jdbc.update("UPDATE index_jobs SET skipped_sample = ARRAY['a/B.java','README.md'], skipped_binary = 2, "
                + "chunks_reused = 90, chunks_embedded = 10, embedding_tokens = 1234 WHERE id = ?", job);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.update("UPDATE index_jobs SET chunks_reused = -1 WHERE id = ?", job))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.update(
                "UPDATE index_jobs SET skipped_sample = array_fill('x'::text, ARRAY[51]) WHERE id = ?", job))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_indexes WHERE indexname = 'idx_code_chunks_reuse'",
                Integer.class)).isEqualTo(1);
    }

    @Test
    void v13RefreshTokensRotateAndRevokeInPostgresWithHashesOnly() {
        assertThat(migration.migrations).anyMatch(m -> "13".equals(m.version));
        long u = user();
        var store = new io.github.syedayan990.codesentinel.auth.JdbcRefreshTokenStore(jdbc);
        java.util.UUID family = java.util.UUID.randomUUID();
        java.time.Instant now = java.time.Instant.now();
        String h1 = "a".repeat(64);
        String h2 = "b".repeat(64);
        long first = store.insert(u, family, h1, now.plusSeconds(600), now.plusSeconds(3600));
        long second = store.insert(u, family, h2, now.plusSeconds(600), now.plusSeconds(3600));
        assertThat(store.findForUpdate(h1)).get().extracting(r -> r.userId()).isEqualTo(u);
        assertThat(store.markReplaced(first, second, now)).isTrue();
        assertThat(store.markReplaced(first, second, now)).isFalse();          // already revoked
        assertThat(store.findForUpdate(h1).orElseThrow().replacedById()).isEqualTo(second);
        assertThat(store.familyActive(family)).isTrue();
        assertThat(store.revokeAllOfUser(u, now)).containsExactly(family);
        assertThat(store.familyActive(family)).isFalse();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> store.insert(u, family, "not-a-hash",
                now.plusSeconds(600), now.plusSeconds(3600)))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> store.insert(u, family, h2,
                now.plusSeconds(600), now.plusSeconds(3600)))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);   // unique hash
    }

    @Test
    void v13LetsReviewRunsBeCancelledAndReposBeDisconnectedButKeepsActionOnlyStates() {
        long u = user();
        long r = repo(u);
        java.util.UUID run = java.util.UUID.randomUUID();
        // A RUNNING run needs an owner and a lease (V6 chk_agent_runs_running_has_lease); a lease-less RUNNING
        // row is refused by the database
        jdbc.update("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps, worker_id, "
                + "lease_expires_at) VALUES (?, ?, ?, 'review', 1, 'RUNNING', 8, 'worker-1', now() + interval '1 minute')",
                run, u, r);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.update(
                        "UPDATE agent_runs SET status = 'WAITING_APPROVAL' WHERE id = ?", run))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(jdbc.update("UPDATE agent_runs SET status = 'CANCELLED' WHERE id = ?", run)).isEqualTo(1);

        chunk(r, "README.md", "markdown", "DOC", null, 1, 2, "x", SHA);
        symbol(r, "X", "CLASS", null, "src/X.java", 1);
        for (String sql : io.github.syedayan990.codesentinel.repos.RepoDisconnectService.DELETES) {
            jdbc.update(sql, r);
        }
        assertThat(jdbc.update("UPDATE repos SET status = 'DISCONNECTED', last_indexed_sha = NULL WHERE id = ?", r))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM code_chunks WHERE repo_id = ?", Integer.class, r)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_runs WHERE repo_id = ?", Integer.class, r))
                .isEqualTo(1);                                                // agent history is kept
        assertThat(jdbc.queryForObject(io.github.syedayan990.codesentinel.repos.RepoDisconnectService.ACTIVE,
                Boolean.class, r, r)).isFalse();
    }

    @Test
    void observabilityAggregatesCountOnlyTheUsersRowsInsideTheWindow() {
        long me = user();
        long other = user();
        long mine = repo(me);
        long theirs = repo(other);
        jdbc.update("INSERT INTO index_jobs (repo_id, user_id, status, chunks_reused, chunks_embedded, embedding_tokens, "
                + "skipped_files) VALUES (?, ?, 'DONE', 100, 5, 900, 2)", mine, me);
        jdbc.update("INSERT INTO index_jobs (repo_id, user_id, status, chunks_reused, chunks_embedded, embedding_tokens, "
                + "created_at) VALUES (?, ?, 'FAILED', 7, 1, 30, now() - interval '40 days')", mine, me);   // outside
        jdbc.update("INSERT INTO index_jobs (repo_id, user_id, status, chunks_reused, chunks_embedded, embedding_tokens) "
                + "VALUES (?, ?, 'DONE', 5000, 5000, 99999)", theirs, other);                             // foreign
        jdbc.update("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps, total_tokens) "
                + "VALUES (?, ?, ?, 'g', 1, 'COMPLETED', 8, 1200)", java.util.UUID.randomUUID(), me, mine);
        jdbc.update("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps, total_tokens) "
                + "VALUES (?, ?, ?, 'g', 1, 'COMPLETED', 8, 777)", java.util.UUID.randomUUID(), other, theirs);

        var q = new io.github.syedayan990.codesentinel.api.ObservabilityQueries(jdbc);
        java.time.Instant since = java.time.Instant.now().minus(java.time.Duration.ofDays(7));
        var t = q.indexTotals(me, since);
        assertThat(t.jobs()).isEqualTo(1);
        assertThat(t.chunksReused()).isEqualTo(100);
        assertThat(t.embeddingTokens()).isEqualTo(900);
        assertThat(t.skippedFiles()).isEqualTo(2);
        assertThat(q.indexDays(me, since)).hasSize(1).first().satisfies(d -> assertThat(d.jobs()).isEqualTo(1));
        assertThat(q.runs(me, since)).singleElement().satisfies(r -> {
            assertThat(r.count()).isEqualTo(1);
            assertThat(r.tokens()).isEqualTo(1200);
            assertThat(r.kind()).isEqualTo("REVIEW");
        });
        assertThat(q.runDays(me, since)).singleElement().satisfies(d -> assertThat(d.tokens()).isEqualTo(1200));
        assertThat(q.repos(me)).singleElement().satisfies(r -> assertThat(r.status()).isEqualTo("READY"));
        assertThat(q.approvals(me, since)).isEmpty();
        assertThat(q.executions(me, since)).isEmpty();
    }

    @Test
    void repositoryMapListsTypesAndFilesOfTheOwnersRepositoryOnly() {
        long owner = user();
        long other = user();
        long repo = repo(owner);
        seedShop(repo);
        long foreign = repo(other);
        chunk(foreign, "SECRET_NOTES.md", "markdown", "DOC", null, 1, 3, "not yours", SHA);
        symbol(foreign, "ForeignService", "CLASS", null, "src/main/java/x/ForeignService.java", 3);

        Optional<ScoredChunk> map = repoMap.build(owner, repo);
        assertThat(map).isPresent();
        RetrievedChunk c = map.get().chunk();
        assertThat(c.id()).isEqualTo(RepoMapBuilder.MAP_ID);
        assertThat(c.filePath()).isEqualTo(RepoMapBuilder.FILE_PATH);
        assertThat(c.content()).contains("org.shop", "ShopApplication", "OrderController", "@SpringBootApplication",
                "@RestController", "README.md", "pom.xml", "application.yml");
        assertThat(c.content()).doesNotContain("ForeignService", "SECRET_NOTES");

        // the other user asking for this repository gets nothing; an empty repository gives no map
        assertThat(repoMap.build(other, repo)).isEmpty();
        assertThat(repoMap.build(owner, repo(owner))).isEmpty();
    }

    @Test
    void overviewQuestionGetsTheMapAndTheOverviewExcerptsOfTheOwnersRepositoryOnly() {
        long owner = user();
        long other = user();
        long repo = repo(owner);
        seedShop(repo);
        long foreign = repo(other);
        chunk(foreign, "README.md", "markdown", "DOC", "README", 1, 5, "# Foreign\nNot yours.", SHA);

        RetrievalResult result = retriever.retrieve(owner, repo, OVERVIEW_QUESTION, unitVector(1));
        List<RetrievedChunk> chunks = result.chunks().stream().map(ScoredChunk::chunk).toList();
        assertThat(chunks).isNotEmpty();
        assertThat(chunks.get(0).id()).isEqualTo(RepoMapBuilder.MAP_ID);              // the map comes first
        assertThat(chunks).extracting(RetrievedChunk::filePath)
                .contains("README.md", "src/main/java/org/shop/ShopApplication.java", "pom.xml");
        assertThat(chunks).allSatisfy(ch -> assertThat(ch.content()).doesNotContain("Foreign"));
        // every real excerpt is a row of this repository (the map is the only synthetic one)
        List<Long> realIds = chunks.stream().map(RetrievedChunk::id).filter(id -> id != RepoMapBuilder.MAP_ID).toList();
        assertThat(realIds).isNotEmpty();
        for (Long id : realIds) {
            assertThat(jdbc.queryForObject("SELECT repo_id FROM code_chunks WHERE id = ?", Long.class, id)).isEqualTo(repo);
        }

        // another user: neither the map nor any overview row of this repository
        RetrievalResult stranger = retriever.retrieve(other, repo, OVERVIEW_QUESTION, unitVector(1));
        assertThat(stranger.chunks()).isEmpty();
    }

    @Test
    void symbolIndexReportsTheWholeTypeAlthoughItsTypeChunkIsHeaderOnly() {
        long owner = user();
        long other = user();
        long repo = repo(owner);
        seedShop(repo);

        SymbolIndexTool.SymbolTarget target = SymbolIndexTool.target("Where is OrderController?").orElseThrow();
        Optional<SymbolIndexTool.Answer> answer = symbols.answer(owner, repoEntity(repo, owner), target);
        assertThat(answer).isPresent();
        Citation c = answer.get().citations().get(0);
        assertThat(c.filePath()).isEqualTo("src/main/java/org/shop/web/OrderController.java");
        assertThat(c.startLine()).isEqualTo(10);
        // header is 10-11; the member chunks end at 60 (the OLD_SHA chunk at 140 is still the same file: the symbol
        // index is commit-agnostic, it only reads the current index of the repository)
        assertThat(c.endLine()).isGreaterThanOrEqualTo(60);

        // owner filter
        assertThat(symbols.answer(other, repoEntity(repo, owner), target)).isEmpty();
    }

    @Test
    void indexedCodeSearchReportsTheTypeExtentWithinTheSameCommit() {
        long owner = user();
        long other = user();
        long repo = repo(owner);
        seedShop(repo);

        List<IndexedCodeSearch.Location> hits = search.search(owner, repo, SHA, "zebrafinch", 10);
        assertThat(hits).hasSize(1);
        IndexedCodeSearch.Location hit = hits.get(0);
        assertThat(hit.path()).isEqualTo("src/main/java/org/shop/web/OrderController.java");
        assertThat(hit.symbol()).isEqualTo("OrderController");
        assertThat(hit.startLine()).isEqualTo(10);
        assertThat(hit.endLine()).isEqualTo(60);                  // not 11 (header), not 140 (old commit)

        // a non-TYPE hit keeps its own range
        List<IndexedCodeSearch.Location> member = search.search(owner, repo, SHA, "place & orders", 10);
        assertThat(member).extracting(IndexedCodeSearch.Location::symbol).contains("OrderController.placeOrder");
        assertThat(member).filteredOn(l -> "OrderController.placeOrder".equals(l.symbol()))
                .allSatisfy(l -> assertThat(l.endLine()).isEqualTo(40));

        // owner filter
        assertThat(search.search(other, repo, SHA, "zebrafinch", 10)).isEmpty();
    }

    @Test
    void entryPointsAreTiedToTheirLanguageAndAContentSignalBeatsAFileName() {
        long owner = user();
        long repo = repo(owner);
        chunk(repo, "app/cli.py", "python", "METHOD", "main", 1, 3, "def main():\n    run()", SHA);
        chunk(repo, "tools/build.js", "javascript", "METHOD", "main", 1, 3, "function main() {}", SHA);
        chunk(repo, "src/components/index.ts", "typescript", "LINES", null, 1, 2, "export * from './Button';", SHA);
        chunk(repo, "src/server.ts", "typescript", "LINES", null, 1, 4, "const app = express();\napp.listen(3000);",
                SHA);
        chunk(repo, "cmd/app/main.go", "go", "METHOD", "main", 5, 9, "func main() {\n\tserve()\n}", SHA);
        chunk(repo, "package.json", "json", "CONFIG", null, 1, 9, "{\"name\": \"shop\"}", SHA);
        String sql = (String) ReflectionTestUtils.getField(HybridRetriever.class, "OVERVIEW_SQL");

        List<Map<String, Object>> rows = jdbc.queryForList(sql, repo, owner, 400);

        // a Python or JavaScript main() is not an entry point; a server's listen and Go's main come before a barrel
        assertThat(rows.stream().filter(r -> ((Number) r.get("overview_rank")).intValue() == 7)
                .map(r -> r.get("file_path"))).containsExactly(
                "src/server.ts", "cmd/app/main.go", "src/components/index.ts");
        assertThat(rows.stream().filter(r -> ((Number) r.get("overview_rank")).intValue() == 6)
                .map(r -> r.get("file_path"))).containsExactly("package.json");
    }

    @Test
    void aMainGuardMakesAnEntryPointOnlyInAProgramFileOrAtTheRoot() {
        long owner = user();
        long repo = repo(owner);
        String guard = "if __name__ == \"__main__\":\n    main()";
        chunk(repo, "src/requests/certs.py", "python", "LINES", null, 10, 17, guard, SHA);
        chunk(repo, "src/tool/__main__.py", "python", "LINES", null, 1, 2, guard, SHA);
        chunk(repo, "run.py", "python", "LINES", null, 1, 2, guard, SHA);
        String sql = (String) ReflectionTestUtils.getField(HybridRetriever.class, "OVERVIEW_SQL");

        List<Map<String, Object>> rows = jdbc.queryForList(sql, repo, owner, 400);

        // a library's helper module with a self-test guard is not the program's entry point
        assertThat(rows.stream().filter(r -> ((Number) r.get("overview_rank")).intValue() == 7)
                .map(r -> r.get("file_path"))).containsExactly("run.py", "src/tool/__main__.py");
    }

    @Test
    void aSelectedFunctionBringsItsCalleeFromTheSameFileOnly() {
        long owner = user();
        long repo = repo(owner);
        chunk(repo, "src/requests/api.py", "python", "METHOD", "request", 14, 59, "def request(method, url):", SHA);
        chunk(repo, "src/requests/sessions.py", "python", "METHOD", "Session.request", 500, 590,
                "def request(self, method, url):", SHA);
        RetrievedChunk get = new RetrievedChunk(1L, "src/requests/api.py", "get", "METHOD", 62, 73,
                "def get(url):\n    return request(\"get\", url)", SHA);

        @SuppressWarnings("unchecked")
        List<ScoredChunk> out = (List<ScoredChunk>) ReflectionTestUtils.invokeMethod(retriever, "withCallees",
                List.of(new ScoredChunk(get, 0.1, 0.3, null)), java.util.Set.of(), 12, owner, repo);

        assertThat(out).extracting(s -> s.chunk().filePath() + "#" + s.chunk().symbolName())
                .containsExactly("src/requests/api.py#get", "src/requests/api.py#request");
        // another user's request finds nothing
        @SuppressWarnings("unchecked")
        List<ScoredChunk> stranger = (List<ScoredChunk>) ReflectionTestUtils.invokeMethod(retriever, "withCallees",
                List.of(new ScoredChunk(get, 0.1, 0.3, null)), java.util.Set.of(), 12, user(), repo);
        assertThat(stranger).hasSize(1);
    }
}
