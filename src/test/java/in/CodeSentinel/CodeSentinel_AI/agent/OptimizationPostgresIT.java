package in.CodeSentinel.CodeSentinel_AI.agent;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import in.CodeSentinel.CodeSentinel_AI.optimize.AnswerCache;
import in.CodeSentinel.CodeSentinel_AI.optimize.OptimizationProperties;
import in.CodeSentinel.CodeSentinel_AI.optimize.ParallelRetrieval;
import in.CodeSentinel.CodeSentinel_AI.optimize.QuestionKey;
import in.CodeSentinel.CodeSentinel_AI.optimize.SymbolIndexTool;
import in.CodeSentinel.CodeSentinel_AI.rag.HybridRetriever;
import in.CodeSentinel.CodeSentinel_AI.rag.KeywordQueryBuilder;
import in.CodeSentinel.CodeSentinel_AI.rag.RagProperties;
import in.CodeSentinel.CodeSentinel_AI.rag.RetrievalResult;
import in.CodeSentinel.CodeSentinel_AI.rag.api.ChatAnswer;
import in.CodeSentinel.CodeSentinel_AI.rag.api.Citation;
import in.CodeSentinel.CodeSentinel_AI.rag.api.RetrievalStats;
import in.CodeSentinel.CodeSentinel_AI.repos.Repo;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Part 10 on a REAL PostgreSQL + pgvector: V9 verification (Step 2), the semantic answer cache, the owner-filtered
 * symbol index, and parallel retrieval under connection-pool saturation.
 *
 * <p>Opt-in and guarded exactly like the other PostgreSQL tests: a DISPOSABLE local {@code *_migration_test}
 * database named by {@code -Dcodesentinel.migration.test.url}, confirmed by the server, EMPTY before Flyway.
 * No Redis (the exact-cache half is a no-op stand-in here), no OpenAI.
 */
@EnabledIfSystemProperty(named = AgentRunsMigrationIT.URL_PROPERTY, matches = "(?s).*")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OptimizationPostgresIT {

    private static final String NON_EMPTY_PROBE = """
            SELECT
              (SELECT count(*) FROM pg_namespace
                WHERE nspname NOT LIKE 'pg\\_%' AND nspname NOT IN ('information_schema', 'public'))   AS schemas,
              (SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname NOT LIKE 'pg\\_%' AND n.nspname <> 'information_schema')              AS relations,
              (SELECT count(*) FROM pg_extension WHERE extname <> 'plpgsql')                          AS extensions
            """;
    static final String SHA = "0123456789abcdef0123456789abcdef01234567";
    static final String NEW_SHA = "fedcba9876543210fedcba9876543210fedcba98";
    static final int POOL = 4;

    static HikariDataSource dataSource;
    private MigrateResult migration;
    private JdbcTemplate jdbc;
    private long userA;
    private long userB;
    private long repoA;
    private long repoB;
    private AnnotationConfigApplicationContext spring;
    private HybridRetriever retriever;

    // ------------------------------------------------------------------ setup

    @BeforeAll
    void verifyTargetMigrateAndSeed() throws Exception {
        String url = System.getProperty(AgentRunsMigrationIT.URL_PROPERTY);
        AgentRunsMigrationIT.TestDatabase target = AgentRunsMigrationIT.validateUrl(url);
        String dbUser = AgentRunsMigrationIT.requireUser(System.getProperty(AgentRunsMigrationIT.USER_PROPERTY));
        String password = System.getenv(AgentRunsMigrationIT.PASSWORD_ENV);
        dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(url);
        dataSource.setDataSourceProperties(AgentRunsMigrationIT.connectionProperties(dbUser, password));
        dataSource.setMaximumPoolSize(POOL);
        dataSource.setConnectionTimeout(10_000);
        dataSource.setPoolName("optimization-it");
        try (Connection probe = dataSource.getConnection()) {
            try (Statement s = probe.createStatement(); ResultSet rs = s.executeQuery(
                    "SELECT current_database(), host(inet_server_addr()), inet_server_port()")) {
                rs.next();
                AgentRunsMigrationIT.verifyServer(target, rs.getString(1), rs.getString(2), (Integer) rs.getObject(3));
            }
            try (Statement s = probe.createStatement(); ResultSet rs = s.executeQuery(NON_EMPTY_PROBE)) {
                rs.next();
                for (String kind : new String[]{"schemas", "relations", "extensions"}) {
                    if (rs.getLong(kind) != 0) {
                        throw new IllegalStateException("Refusing: database '" + target.database() + "' is not empty");
                    }
                }
            }
        }
        migration = Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .cleanDisabled(true).load().migrate();
        jdbc = new JdbcTemplate(dataSource);

        userA = jdbc.queryForObject("INSERT INTO users (github_id, login) VALUES (101, 'owner-a') RETURNING id", Long.class);
        userB = jdbc.queryForObject("INSERT INTO users (github_id, login) VALUES (102, 'owner-b') RETURNING id", Long.class);
        repoA = repo(userA, 501);
        repoB = repo(userB, 502);       // same full name and commit, different owner
        seedChunks(repoA);
        seedChunks(repoB);

        Wiring.dataSource = dataSource;
        spring = new AnnotationConfigApplicationContext(Wiring.class);
        retriever = spring.getBean(HybridRetriever.class);
    }

    @AfterAll
    void close() {
        if (spring != null) {
            spring.close();
        }
        if (dataSource != null) {
            dataSource.close();
        }
    }

    /** Spring only for the @Transactional proxy of HybridRetriever (as in production). */
    @Configuration
    @EnableTransactionManagement
    static class Wiring {
        static DataSource dataSource;

        @Bean
        DataSource dataSource() {
            return dataSource;
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource ds) {
            return new DataSourceTransactionManager(ds);
        }

        @Bean
        JdbcTemplate jdbcTemplate(DataSource ds) {
            return new JdbcTemplate(ds);
        }

        @Bean
        HybridRetriever hybridRetriever(JdbcTemplate jdbc) {
            return new HybridRetriever(jdbc, new KeywordQueryBuilder(), new RagProperties(20, 20, 6, 60, 0.8, 24000));
        }
    }

    private long repo(long user, long githubId) {
        return jdbc.queryForObject("""
                INSERT INTO repos (user_id, github_repo_id, full_name, default_branch, is_private, status, last_indexed_sha)
                VALUES (?, ?, 'octo/shop', 'main', false, 'READY', ?) RETURNING id""", Long.class, user, githubId, SHA);
    }

    static String unit(int hot) {
        float[] v = new float[1536];
        v[hot] = 1f;
        return in.CodeSentinel.CodeSentinel_AI.rag.VectorLiteral.of(v);
    }

    static float[] unitVector(int hot) {
        float[] v = new float[1536];
        v[hot] = 1f;
        return v;
    }

    private void seedChunks(long repo) {
        String[][] chunks = {
                {"src/owner/OwnerController.java", "TYPE", "OwnerController", "10", "120",
                        "class OwnerController { String processFindForm(Owner owner) { return owners.findByLastName(owner); } }"},
                {"src/owner/OwnerController.java", "METHOD", "OwnerController.processFindForm", "40", "60",
                        "String processFindForm(Owner owner) { return owners.findByLastName(owner); }"},
                {"src/owner/PetValidator.java", "TYPE", "PetValidator", "30", "70",
                        "class PetValidator implements Validator { int MAX_NAME_LENGTH = 30; void validate(Object pet) {} }"},
                {"src/vet/VetController.java", "TYPE", "VetController", "5", "50",
                        "class VetController { String showVetList(Map model) { return vets.findAll(); } }"}};
        for (int i = 0; i < chunks.length; i++) {
            String[] c = chunks[i];
            jdbc.update("""
                    INSERT INTO code_chunks (repo_id, file_path, language, chunk_type, symbol_name, start_line, end_line,
                                             content, content_hash, commit_sha, embedding_model, embedding)
                    VALUES (?, ?, 'java', ?, ?, ?, ?, ?, ?, ?, 'text-embedding-3-small', ?::vector)""",
                    repo, c[0], c[1], c[2], Integer.parseInt(c[3]), Integer.parseInt(c[4]), c[5],
                    QuestionKey.exactHash(repo + c[0] + i), SHA, unit(i));
        }
        jdbc.update("INSERT INTO symbols (repo_id, name, kind, parent_name, file_path, line_number) VALUES "
                + "(?, 'OwnerController', 'CLASS', NULL, 'src/owner/OwnerController.java', 10),"
                + "(?, 'OwnerController', 'CONSTRUCTOR', 'OwnerController', 'src/owner/OwnerController.java', 20),"
                + "(?, 'processFindForm', 'METHOD', 'OwnerController', 'src/owner/OwnerController.java', 40),"
                + "(?, 'PetValidator', 'CLASS', NULL, 'src/owner/PetValidator.java', 30)",
                repo, repo, repo, repo);
        for (int i = 0; i < 6; i++) {        // an ambiguous name: six declarations
            jdbc.update("INSERT INTO symbols (repo_id, name, kind, parent_name, file_path, line_number) "
                    + "VALUES (?, 'save', 'METHOD', ?, ?, 5)", repo, "Repo" + i, "src/r/Repo" + i + ".java");
        }
    }

    /**
     * Phase O0: tied candidates come back in one stable order. 50 chunks share the SAME embedding and the SAME text, so
     * their vector distances and keyword scores tie exactly, and there are more of them than vector-top-k (40), so the
     * tie-breaker (c.id, HybridRetriever) decides which ones make the cut. Before it, tied rows came back in any order
     * under concurrent load; now every call, sequential or concurrent, gets the identical result, lowest ids first.
     */
    @Test
    void tiedCandidatesAlwaysComeBackInTheSameOrder() throws Exception {
        long tiedRepo = repo(userA, 777);
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            // file names are inserted in reverse, so id order and name order disagree: only c.id can explain the result
            String file = "src/tied/Tied" + String.format("%02d", 49 - i) + ".java";
            ids.add(jdbc.queryForObject("""
                    INSERT INTO code_chunks (repo_id, file_path, language, chunk_type, symbol_name, start_line, end_line,
                                             content, content_hash, commit_sha, embedding_model, embedding)
                    VALUES (?, ?, 'java', 'TYPE', ?, 1, 5, 'class Tied { int tiedValue; }', ?, ?,
                            'text-embedding-3-small', ?::vector) RETURNING id""", Long.class,
                    tiedRepo, file, "Tied" + i, QuestionKey.exactHash("tied" + i), SHA, unit(9)));
        }
        String question = "What is tiedValue in Tied?";
        RetrievalResult first = retriever.retrieve(userA, tiedRepo, question, unitVector(9));
        List<Long> returned = first.chunks().stream().map(c -> c.chunk().id()).toList();
        assertThat(returned).isNotEmpty().isSubsetOf(ids);
        assertThat(returned).as("ties are broken by id: lowest ids first, ascending").isSorted()
                .containsExactlyElementsOf(ids.stream().sorted().limit(returned.size()).toList());

        for (int i = 0; i < 40; i++) {
            assertThat(retriever.retrieve(userA, tiedRepo, question, unitVector(9))).as("sequential call " + i)
                    .isEqualTo(first);
        }
        List<Future<RetrievalResult>> concurrent = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 40; i++) {
                concurrent.add(pool.submit(() -> retriever.retrieve(userA, tiedRepo, question, unitVector(9))));
            }
            for (Future<RetrievalResult> f : concurrent) {
                assertThat(f.get(60, TimeUnit.SECONDS)).as("concurrent call").isEqualTo(first);
            }
        }
    }

    private Repo repoEntity(long id, long owner, String sha) {
        Repo r = new Repo(owner, 555L, "octo/shop", "main", false);
        ReflectionTestUtils.setField(r, "id", id);
        r.markReady(sha);
        return r;
    }

    // ------------------------------------------------------------------ Step 2: V9 verification

    @Test
    void v1ToV10AreAppliedAndV9HasEverythingTheCacheNeeds() {
        assertThat(migration.migrationsExecuted)   // Phase O0: was 10 (V10 newest); V11-V13 came in Phases J and K
                .isEqualTo(MigrationFiles.count());
        assertThat(migration.targetSchemaVersion).isEqualTo(MigrationFiles.latestVersion());

        Map<String, String> types = new java.util.HashMap<>();
        jdbc.query("""
                SELECT a.attname, format_type(a.atttypid, a.atttypmod) AS t, a.attnotnull
                FROM pg_attribute a WHERE a.attrelid = 'answer_cache'::regclass AND a.attnum > 0 AND NOT a.attisdropped
                """, rs -> {
            types.put(rs.getString(1), rs.getString(2) + (rs.getBoolean(3) ? " NOT NULL" : ""));
        });
        assertThat(types).containsEntry("id", "bigint NOT NULL")
                .containsEntry("repo_id", "bigint NOT NULL")
                .containsEntry("commit_sha", "character varying(40) NOT NULL")
                .containsEntry("question_hash", "character(64) NOT NULL")
                .containsEntry("guard_hash", "character(64) NOT NULL")
                .containsEntry("question_embedding", "vector(1536) NOT NULL")
                .containsEntry("answer_json", "jsonb NOT NULL")
                .containsEntry("model", "character varying(100)")
                .containsEntry("hits", "integer NOT NULL")
                .containsEntry("created_at", "timestamp with time zone NOT NULL")
                .containsEntry("expires_at", "timestamp with time zone NOT NULL");

        List<String> constraints = jdbc.queryForList(
                "SELECT conname FROM pg_constraint WHERE conrelid = 'answer_cache'::regclass", String.class);
        assertThat(constraints).contains("uq_answer_cache_question", "chk_answer_cache_hits", "chk_answer_cache_expiry",
                "chk_answer_cache_commit_sha", "chk_answer_cache_question_hash", "chk_answer_cache_guard_hash",
                "chk_answer_cache_model", "chk_answer_cache_answer_json");
        assertThat(jdbc.queryForObject("""
                SELECT confdeltype FROM pg_constraint WHERE conrelid = 'answer_cache'::regclass AND contype = 'f'
                  AND confrelid = 'repos'::regclass""", String.class)).isEqualTo("c");     // ON DELETE CASCADE
        assertThat(jdbc.queryForObject("SELECT pg_get_indexdef('idx_answer_cache_lookup'::regclass)", String.class))
                .contains("(repo_id, commit_sha, guard_hash, expires_at)");
        assertThat(jdbc.queryForObject("SELECT pg_get_indexdef('idx_answer_cache_repo_created'::regclass)", String.class))
                .contains("(repo_id, created_at DESC)");
        assertThat(jdbc.queryForObject("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = "
                + "'chk_agent_runs_token_budget'", String.class)).contains("8000").contains("1000000");
    }

    @Test
    void v9RejectsMalformedRowsThatTheCacheMustNeverWrite() {
        String insert = """
                INSERT INTO answer_cache (repo_id, commit_sha, question_hash, guard_hash, question_embedding, answer_json,
                                          model, expires_at)
                VALUES (?, ?, ?, ?, ?::vector, ?::jsonb, ?, now() + interval '1 hour')""";
        String hash = QuestionKey.exactHash("q");
        String json = "{\"answer\":\"a\",\"found\":true,\"grounded\":true,\"citations\":[],\"model\":null}";
        assertThatThrownBy(() -> jdbc.update(insert, repoA, SHA.toUpperCase(), hash, hash, unit(1), json, null))
                .isInstanceOf(DataAccessException.class);                              // upper-case SHA
        assertThatThrownBy(() -> jdbc.update(insert, repoA, SHA, "ABC", hash, unit(1), json, null))
                .isInstanceOf(DataAccessException.class);                              // not a SHA-256 hex
        assertThatThrownBy(() -> jdbc.update(insert, repoA, SHA, hash, hash, unit(1),
                "{\"answer\":\"a\",\"found\":true,\"grounded\":true}", null))
                .isInstanceOf(DataAccessException.class);                              // no citations array
        assertThatThrownBy(() -> jdbc.update(insert, repoA, SHA, hash, hash, unit(1), json, " "))
                .isInstanceOf(DataAccessException.class);                              // blank model
        assertThat(jdbc.queryForObject("SELECT count(*) FROM answer_cache WHERE question_hash = ?", Integer.class, hash))
                .isZero();
    }

    // ------------------------------------------------------------------ semantic cache

    private AnswerCache cache(int maxEntries) {
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenReturn(ops);
        return new AnswerCache(redis, jdbc, JsonMapper.builder().build(), new OptimizationProperties(true,
                new OptimizationProperties.Cache(true, true, Duration.ofHours(1), 0.08, maxEntries, true), null, null,
                null));
    }

    private static ChatAnswer grounded(String sha, String text) {
        return new ChatAnswer(text, true, true, List.of(Citation.of(1, "octo/shop", sha,
                "src/owner/OwnerController.java", 40, 60, "OwnerController.processFindForm")), true, "gpt-test", null,
                new RetrievalStats(1, 1, 1, 0.1), 5);
    }

    private int rows(long repo) {
        return jdbc.queryForObject("SELECT count(*) FROM answer_cache WHERE repo_id = ?", Integer.class, repo);
    }

    @Test
    void theSemanticCacheMatchesTheSameGuardAndMeaningForTheOwnerAtTheCommitOnly() {
        jdbc.update("DELETE FROM answer_cache");
        AnswerCache cache = cache(500);
        Repo a = repoEntity(repoA, userA, SHA);
        String q = "What does OwnerController.processFindForm return?";
        cache.store(a, q, unitVector(7), grounded(SHA, "It returns the owners list view [1]."));
        assertThat(rows(repoA)).isOne();
        String stored = jdbc.queryForObject("SELECT answer_json::text FROM answer_cache WHERE repo_id = ?", String.class,
                repoA);
        assertThat(stored).doesNotContain("What does").doesNotContain("return?");   // the question is never stored

        // a paraphrase with the same guard, nearly the same embedding: a hit
        float[] near = unitVector(7);
        near[8] = 0.2f;
        assertThat(cache.semantic(userA, a, "what does OwnerController.processFindForm return", near))
                .hasValueSatisfying(h -> {
                    assertThat(h.answeredBy()).isEqualTo(ChatAnswer.BY_SEMANTIC_CACHE);
                    assertThat(h.answer().answer()).isEqualTo("It returns the owners list view [1].");
                });
        assertThat(jdbc.queryForObject("SELECT hits FROM answer_cache WHERE repo_id = ?", Integer.class, repoA)).isOne();

        // same meaning, different guard (callers vs callee direction): a miss
        assertThat(cache.semantic(userA, a, "who calls OwnerController.processFindForm", unitVector(7))).isEmpty();
        // same guard, far meaning: a miss
        assertThat(cache.semantic(userA, a, "What does OwnerController.processFindForm return?", unitVector(300)))
                .isEmpty();
        // another owner asking about repo A (impossible after the ownership check, still filtered in SQL): a miss
        assertThat(cache.semantic(userB, a, q, unitVector(7))).isEmpty();
        // the other owner's repository with the same name and commit: a miss
        assertThat(cache.semantic(userB, repoEntity(repoB, userB, SHA), q, unitVector(7))).isEmpty();
        // a new index of repo A: a miss, and storing under the new commit prunes the old commit's rows
        Repo reindexed = repoEntity(repoA, userA, NEW_SHA);
        assertThat(cache.semantic(userA, reindexed, q, unitVector(7))).isEmpty();
        cache.store(reindexed, "Where does VetController.showVetList read vets from?", unitVector(9),
                grounded(NEW_SHA, "From the vets repository [1]."));
        assertThat(jdbc.queryForList("SELECT commit_sha FROM answer_cache WHERE repo_id = ?", String.class, repoA))
                .containsExactly(NEW_SHA);
    }

    @Test
    void expiredTamperedAndUngroundedEntriesAreNeverServedAndTheCapHolds() {
        jdbc.update("DELETE FROM answer_cache");
        AnswerCache cache = cache(3);
        Repo a = repoEntity(repoA, userA, SHA);
        String q = "What does PetValidator.validate check?";

        // ungrounded: never stored
        cache.store(a, q, unitVector(3), new ChatAnswer("It checks the name [1].", true, false,
                grounded(SHA, "x").citations(), true, "gpt-test", null, null, 5));
        assertThat(rows(repoA)).isZero();

        // expired: a miss
        cache.store(a, q, unitVector(3), grounded(SHA, "It checks the pet name [1]."));
        jdbc.update("UPDATE answer_cache SET created_at = now() - interval '2 hours', expires_at = now() - interval "
                + "'1 hour' WHERE repo_id = ?", repoA);
        assertThat(cache.semantic(userA, a, q, unitVector(3))).isEmpty();

        // tampered (an external image slipped into the stored answer): a miss, and the row is removed
        jdbc.update("DELETE FROM answer_cache");
        cache.store(a, q, unitVector(3), grounded(SHA, "It checks the pet name [1]."));
        jdbc.update("UPDATE answer_cache SET answer_json = jsonb_set(answer_json, '{answer}', "
                + "'\"See [1] ![x](https://evil.example/c)\"') WHERE repo_id = ?", repoA);
        assertThat(cache.semantic(userA, a, q, unitVector(3))).isEmpty();
        assertThat(rows(repoA)).isZero();

        // the per-repository cap keeps the newest 3
        for (int i = 0; i < 5; i++) {
            cache.store(a, "What does PetValidator.validate return for " + i + " pets?", unitVector(20 + i),
                    grounded(SHA, "It returns errors [1]."));
        }
        assertThat(rows(repoA)).isEqualTo(3);
        // deleting the repository deletes its cache rows (ON DELETE CASCADE) - verified on a throwaway repository
        long throwaway = repo(userA, 777);
        cache.store(repoEntity(throwaway, userA, SHA), q, unitVector(3), grounded(SHA, "It checks the pet name [1]."));
        assertThat(rows(throwaway)).isOne();
        jdbc.update("DELETE FROM repos WHERE id = ?", throwaway);
        assertThat(rows(throwaway)).isZero();
    }

    // ------------------------------------------------------------------ symbol index

    @Test
    void theSymbolIndexAnswersOnlyFromTheOwnersRepositoryAndOnlyWhenUnambiguous() {
        SymbolIndexTool tool = new SymbolIndexTool(jdbc);
        Repo a = repoEntity(repoA, userA, SHA);

        assertThat(tool.answer(userA, a, SymbolIndexTool.target("Where is OwnerController?").orElseThrow()))
                .hasValueSatisfying(ans -> {
                    assertThat(ans.text()).isEqualTo(
                            "`OwnerController` is a class in `src/owner/OwnerController.java`, declared at line 10 [1].");
                    assertThat(ans.citations()).singleElement().satisfies(c -> assertThat(c.url()).isEqualTo(
                            "https://github.com/octo/shop/blob/" + SHA + "/src/owner/OwnerController.java#L10-L120"));
                });
        assertThat(tool.answer(userA, a, SymbolIndexTool.target("Which file defines OwnerController.processFindForm?")
                .orElseThrow())).hasValueSatisfying(ans -> assertThat(ans.text()).contains("method of `OwnerController`"));
        assertThat(tool.answer(userA, a, SymbolIndexTool.target("where is petvalidator").orElseThrow()))
                .hasValueSatisfying(ans -> assertThat(ans.text()).startsWith("`PetValidator` is a class"));
        // another user asking about repository A: nothing (owner filter in SQL)
        assertThat(tool.answer(userB, a, SymbolIndexTool.target("Where is OwnerController?").orElseThrow())).isEmpty();
        // too ambiguous (six declarations) and unknown names: normal RAG
        assertThat(tool.answer(userA, a, SymbolIndexTool.target("Where is save?").orElseThrow())).isEmpty();
        assertThat(tool.answer(userA, a, SymbolIndexTool.target("Where is NoSuchThing?").orElseThrow())).isEmpty();
    }

    // ------------------------------------------------------------------ parallel retrieval

    private static final List<String> QUESTIONS = List.of(
            "What does OwnerController.processFindForm return?", "What is MAX_NAME_LENGTH in PetValidator?",
            "Where does VetController showVetList read vets?");

    @Test
    void parallelRetrievalReturnsExactlyTheSequentialResults() {
        ParallelRetrieval parallel = new ParallelRetrieval(2);
        for (int i = 0; i < QUESTIONS.size(); i++) {
            String q = QUESTIONS.get(i);
            RetrievalResult sequential = retriever.retrieve(userA, repoA, q, unitVector(i));
            RetrievalResult prefetched = retriever.retrieveWithLexical(userA, repoA, unitVector(i),
                    retriever.awaitLexical(retriever.startLexical(parallel, userA, repoA, q)));
            assertThat(prefetched).as(q).isEqualTo(sequential);
            assertThat(prefetched.chunks()).as(q).isNotEmpty();
            // owner isolation is unchanged on the parallel path
            RetrievalResult foreign = retriever.retrieveWithLexical(userB, repoA, unitVector(i),
                    retriever.awaitLexical(retriever.startLexical(parallel, userB, repoA, q)));
            assertThat(foreign.chunks()).isEmpty();
        }
        assertThat(parallel.availableSlots()).isEqualTo(2);
    }

    @Test
    void parallelRetrievalNeverStarvesTheConnectionPool() throws Exception {
        ParallelRetrieval parallel = new ParallelRetrieval(POOL - 2);
        HikariPoolMXBean pool = dataSource.getHikariPoolMXBean();
        int requests = 48;
        AtomicInteger failures = new AtomicInteger();
        List<RetrievalResult> results = Collections.synchronizedList(new ArrayList<>());

        // worst case first: every pooled connection is held while the requests start
        List<Connection> held = new ArrayList<>();
        for (int i = 0; i < POOL; i++) {
            held.add(dataSource.getConnection());
        }
        long start = System.nanoTime();
        try (ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int r = 0; r < requests; r++) {
                int n = r;
                futures.add(clients.submit(() -> {
                    try {
                        String q = QUESTIONS.get(n % QUESTIONS.size());
                        HybridRetriever.LexicalPrefetch p = retriever.startLexical(parallel, userA, repoA, q);
                        Thread.sleep(15);                                          // the embedding call
                        results.add(retriever.retrieveWithLexical(userA, repoA, unitVector(n % QUESTIONS.size()),
                                retriever.awaitLexical(p)));
                    } catch (Exception e) {
                        failures.incrementAndGet();
                    }
                    return null;
                }));
            }
            Thread.sleep(1500);                                                    // starved pool for 1.5 s
            for (Connection c : held) {
                c.close();
            }
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        }
        long seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);
        assertThat(failures.get()).as("requests failed (pool timeout or error)").isZero();
        assertThat(results).hasSize(requests);
        assertThat(seconds).as("finished well before any pool timeout").isLessThan(30);
        assertThat(parallel.availableSlots()).as("every background slot released").isEqualTo(POOL - 2);
        for (int i = 0; i < QUESTIONS.size(); i++) {
            RetrievalResult expected = retriever.retrieve(userA, repoA, QUESTIONS.get(i), unitVector(i));
            int idx = i;
            assertThat(results.stream().filter(r -> r.equals(expected)).count()).as(QUESTIONS.get(idx))
                    .isEqualTo(requests / QUESTIONS.size());
        }
        Thread.sleep(200);
        assertThat(pool.getActiveConnections()).isZero();
        assertThat(pool.getThreadsAwaitingConnection()).isZero();
    }

    @Test
    void aSlotCountThatCouldStarveThePoolFailsStartup() {
        OptimizationProperties tooMany = new OptimizationProperties(true, null, null, null,
                new OptimizationProperties.ParallelRetrieval(true, POOL - 1));
        OptimizationProperties ok = new OptimizationProperties(true, null, null, null,
                new OptimizationProperties.ParallelRetrieval(true, POOL - 2));
        StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("dataSource", dataSource));
        assertThatThrownBy(() -> new ParallelRetrieval(tooMany, beans.getBeanProvider(DataSource.class)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("connection-pool size minus 2");
        assertThat(new ParallelRetrieval(ok, beans.getBeanProvider(DataSource.class)).availableSlots())
                .isEqualTo(POOL - 2);
    }
}
