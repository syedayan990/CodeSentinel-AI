package in.CodeSentinel.CodeSentinel_AI.agent;

import in.CodeSentinel.CodeSentinel_AI.rag.api.Citation;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.InputStream;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Part 10 Stage 1: the V9 migration ({@code answer_cache}, {@code agent_runs.token_budget}) against a fresh
 * disposable database.
 *
 * <p>Same opt-in and safety gates as {@link AgentRunRepositoryPostgresIT} (it lives in this package to reuse
 * {@link AgentRunsMigrationIT}'s package-private guards): a single loopback host, a {@code *_migration_test}
 * database that the server confirms, and an EMPTY database before Flyway runs V1–V9. Never codesentinel_db.
 *
 * <pre>
 * .\mvnw.cmd -o test "-Dtest=AnswerCacheV9PostgresIT" "-Dsurefire.failIfNoSpecifiedTests=false"
 *     "-Dcodesentinel.migration.test.url=jdbc:postgresql://localhost:55432/answer_cache_migration_test"
 *     "-Dcodesentinel.migration.test.user=..."
 * </pre>
 */
@EnabledIfSystemProperty(named = AgentRunsMigrationIT.URL_PROPERTY, matches = "(?s).*")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AnswerCacheV9PostgresIT {

    /** Same object kinds as AgentRunsMigrationIT's probe (that constant is private there). */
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

    /** SHA-256 of V1–V8 recorded before V9 was added; V9 must never require changing them. */
    /*
     * Phase O0 follow-up: SHA-256 of each file's LF content as committed in git (`git show HEAD:<file>`), hashed after
     * CRLF -> LF ({@link MigrationFiles#lfBytes}). V1-V4 were first recorded from a Windows working copy where they were
     * CRLF, so CI's LF checkout failed although the content never changed (each file was committed once; identical
     * after line-ending normalisation). Any other change to a migration still fails this check.
     */
    static final Map<String, String> V1_TO_V8 = orderedMap(
            "V1__init.sql", "d5b9ec6bd90ab9e7fa6cf2a15b9360bfb20e9d35e652feb8cb757cbd78891917",
            "V2__oauth_tokens_and_repos.sql", "a99e2d4fc4cb0dd9caf3084e77bf0a07192ca0eb23e74cc95d4781911af15395",
            "V3__indexing.sql", "1f9fc021376036702173691c565209e14b5d6bc007f4de6cec4ae822feeaa098",
            "V4__chunk_fulltext_search.sql", "3e178ae74d25d893a3cfcd85511cec5ece7e530816ed9d8e1ce7b572f9bf2970",
            "V5__agent_runs.sql", "3f565931479ef31eb479416edbd88f94360e973ebbb72d49cb63abcc12999531",
            "V6__agent_run_leases.sql", "4520c3c3f911720151a77b2ae622c27d89cf5548e2e59b87829a20f42506baab",
            "V7__approvals_outbox_audit.sql", "17710b55b116b401029f3b998848e67fbcec642738c89698ca5a010274e2bb6a",
            "V8__guardrails_taint.sql", "520a2ee3b33112342b9ec876b95b7e7f5dbfb7ccb96a748723caab4b76864d14");

    private static final String CHECK = "23514";
    private static final String UNIQUE = "23505";
    private static final String FK = "23503";
    private static final String RESTRICT = "23001";
    private static final String DIMENSION = "22000";

    private static final String SHA1 = "a".repeat(40);
    private static final String SHA1_OTHER = "b".repeat(40);
    /** A SHA-256 commit id: deliberately unsupported by V9 (SHA-256 is deferred). */
    private static final String SHA256_COMMIT = "c".repeat(64);
    private static final String TOO_LONG = "22001";
    private static final String GUARD = "2".repeat(64);
    private static final String GUARD_OTHER = "3".repeat(64);

    /** The statements CacheAdvisor will run (Part 10 patch), parameterised exactly the same way. */
    private static final String LOOKUP = """
            SELECT id, answer_json::text AS answer_json, question_embedding <=> ?::vector AS distance
            FROM answer_cache
            WHERE repo_id = ? AND commit_sha = ? AND guard_hash = ? AND expires_at > now()
            ORDER BY question_embedding <=> ?::vector
            LIMIT 1
            """;
    private static final String STORE = """
            INSERT INTO answer_cache (repo_id, commit_sha, question_hash, guard_hash, question_embedding,
                                      answer_json, model, expires_at)
            VALUES (?, ?, ?, ?, ?::vector, ?::jsonb, ?, now() + make_interval(secs => ?))
            ON CONFLICT (repo_id, commit_sha, question_hash) DO UPDATE
                SET guard_hash = EXCLUDED.guard_hash, question_embedding = EXCLUDED.question_embedding,
                    answer_json = EXCLUDED.answer_json, model = EXCLUDED.model, expires_at = EXCLUDED.expires_at
            """;
    private static final String HIT = "UPDATE answer_cache SET hits = hits + 1 WHERE id = ?";
    private static final String PRUNE = "DELETE FROM answer_cache WHERE repo_id = ? AND (commit_sha <> ? OR expires_at <= now())";

    /** The shape CacheAdvisor.CachedAnswer serializes to (that class arrives in Stage 2). */
    record CachedAnswerShape(String answer, boolean found, boolean grounded, List<Citation> citations, String model) {
    }

    private final AtomicLong ids = new AtomicLong(70_000);
    private MigrateResult migration;
    private JdbcTemplate jdbc;
    private JsonMapper json;
    private long user;
    private long repo;

    @BeforeAll
    void verifyTargetMigrateAndWire() throws Exception {
        String url = System.getProperty(AgentRunsMigrationIT.URL_PROPERTY);
        AgentRunsMigrationIT.TestDatabase target = AgentRunsMigrationIT.validateUrl(url);    // before any connection
        String dbUser = AgentRunsMigrationIT.requireUser(System.getProperty(AgentRunsMigrationIT.USER_PROPERTY));
        String password = System.getenv(AgentRunsMigrationIT.PASSWORD_ENV);
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url);
        dataSource.setConnectionProperties(AgentRunsMigrationIT.connectionProperties(dbUser, password));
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

        // the project's JsonMapper exactly as Spring Boot configures it (Jackson auto-configuration only)
        AtomicReference<JsonMapper> mapper = new AtomicReference<>();
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
                .run(ctx -> mapper.set(ctx.getBean(JsonMapper.class)));
        json = mapper.get();

        user = newUser();
        repo = newRepo(user);
    }

    // ------------------------------------------------------------------ helpers

    private long newUser() {
        long n = ids.incrementAndGet();
        return jdbc.queryForObject("INSERT INTO users (github_id, login) VALUES (?, ?) RETURNING id", Long.class,
                n, "user" + n);
    }

    private long newRepo(long owner) {
        long n = ids.incrementAndGet();
        return jdbc.queryForObject("""
                INSERT INTO repos (user_id, github_repo_id, full_name, default_branch, is_private, status, last_indexed_sha)
                VALUES (?, ?, ?, 'main', false, 'READY', ?) RETURNING id""", Long.class, owner, n, "owner/r" + n, SHA1);
    }

    /** A 1536-dimension vector pointing mostly along axis {@code axis}. */
    private static String vector(int axis) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < 1536; i++) {
            sb.append(i > 0 ? "," : "").append(i == axis ? "1" : "0.01");
        }
        return sb.append(']').toString();
    }

    private static String hash(long n) {
        return String.format("%064x", n);
    }

    /** answer_json produced by the project's JsonMapper from the real Citation type. */
    private String answerJson(String answer, String model) {
        return json.writeValueAsString(new CachedAnswerShape(answer, true, true,
                List.of(new Citation(1, "src/main/java/org/x/PetValidator.java", 10, 20, "PetValidator",
                        "https://github.com/owner/r/blob/" + SHA1 + "/src/main/java/org/x/PetValidator.java#L10-L20")),
                model));
    }

    private int store(long repoId, String commit, String questionHash, String guard, String vector, String answerJson,
                      String model, double ttlSeconds) {
        return jdbc.update(STORE, repoId, commit, questionHash, guard, vector, answerJson, model, ttlSeconds);
    }

    /** Raw insert with every column under the caller's control (for constraint checks). */
    private void insertRaw(long repoId, String commit, String questionHash, String guard, String vector,
                           String answerJson, String model) {
        jdbc.update("""
                INSERT INTO answer_cache (repo_id, commit_sha, question_hash, guard_hash, question_embedding, answer_json,
                                          model, expires_at)
                VALUES (?, ?, ?, ?, ?::vector, ?::jsonb, ?, now() + interval '1 day')""",
                repoId, commit, questionHash, guard, vector, answerJson, model);
    }

    private static void rejects(String sqlState, Runnable statement) {
        assertThatThrownBy(statement::run).isInstanceOf(DataAccessException.class)
                .satisfies(e -> assertThat(sqlState(e)).isEqualTo(sqlState));
    }

    private static String sqlState(Throwable e) {
        List<Throwable> seen = new ArrayList<>();
        for (Throwable t = e; t != null && !seen.contains(t); t = t.getCause()) {
            seen.add(t);
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
        }
        return null;
    }

    private static Map<String, String> orderedMap(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    private UUID insertRun(Integer tokenBudget) {
        UUID id = UUID.randomUUID();
        if (tokenBudget == null) {
            // the Part 7 INSERT_RUN statement, unchanged: token_budget is not named
            jdbc.update("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps)"
                    + " VALUES (?, ?, ?, ?, ?, 'QUEUED', ?)", id, user, repo, "review", 3, 8);
        } else {
            jdbc.update("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps, token_budget)"
                    + " VALUES (?, ?, ?, ?, ?, 'QUEUED', ?, ?)", id, user, repo, "review", 3, 8, tokenBudget);
        }
        return id;
    }

    // ------------------------------------------------------------------ migration

    @Test
    void cleanV1ToV10MigrationSucceeds() {
        assertThat(migration.success).isTrue();
        assertThat(migration.migrationsExecuted)   // Phase O0: was 10 (V10 newest); V11-V13 came in Phases J and K
                .isEqualTo(MigrationFiles.count());
        assertThat(migration.targetSchemaVersion).isEqualTo(MigrationFiles.latestVersion());
        assertThat(jdbc.queryForList("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank",
                String.class)).containsExactlyElementsOf(MigrationFiles.versions().stream().map(String::valueOf).toList());   // Phase O0: was "1".."10"; V11-V13 came in Phases J and K
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).endsWith("_migration_test");

        assertThat(jdbc.queryForList("SELECT conname FROM pg_constraint WHERE conrelid = 'answer_cache'::regclass"
                + " AND contype IN ('c', 'u', 'f', 'p')", String.class)).containsExactlyInAnyOrder(
                "answer_cache_pkey", "answer_cache_repo_id_fkey", "uq_answer_cache_question", "chk_answer_cache_hits",
                "chk_answer_cache_expiry", "chk_answer_cache_commit_sha", "chk_answer_cache_question_hash",
                "chk_answer_cache_guard_hash", "chk_answer_cache_model", "chk_answer_cache_answer_json");
        assertThat(jdbc.queryForList("SELECT indexname FROM pg_indexes WHERE tablename = 'answer_cache'", String.class))
                .containsExactlyInAnyOrder("answer_cache_pkey", "uq_answer_cache_question", "idx_answer_cache_lookup",
                        "idx_answer_cache_repo_created");
        assertThat(jdbc.queryForObject("SELECT confdeltype::text FROM pg_constraint WHERE conname = 'answer_cache_repo_id_fkey'",
                String.class)).isEqualTo("c");
        assertThat(jdbc.queryForObject("SELECT pg_get_constraintdef(oid) FROM pg_constraint"
                + " WHERE conname = 'chk_agent_runs_token_budget'", String.class)).contains("8000", "1000000");
        assertThat(jdbc.queryForObject("SELECT pg_get_constraintdef(oid) FROM pg_constraint"
                + " WHERE conname = 'chk_answer_cache_commit_sha'", String.class)).contains("{40}").doesNotContain("{64}");
        assertThat(jdbc.queryForObject("SELECT character_maximum_length FROM information_schema.columns"
                + " WHERE table_name = 'answer_cache' AND column_name = 'commit_sha'", Integer.class)).isEqualTo(40);
        // V9 adds no foreign key to agent_runs/agent_steps: the Part 7/8 delete rules are unchanged
        assertThat(jdbc.queryForList("SELECT conname || '=' || confdeltype::text FROM pg_constraint WHERE contype = 'f'"
                + " AND conrelid IN ('agent_runs'::regclass, 'agent_steps'::regclass) ORDER BY 1", String.class))
                .containsExactly("fk_agent_runs_repo_owner=r", "fk_agent_runs_source_owner=r", "fk_agent_runs_user=r",
                        "fk_agent_steps_run=c");
    }

    @Test
    void v1ToV8AreByteIdenticalToTheirRecordedHashes() throws Exception {
        for (Map.Entry<String, String> e : V1_TO_V8.entrySet()) {
            try (InputStream in = getClass().getResourceAsStream("/db/migration/" + e.getKey())) {
                assertThat(in).as(e.getKey()).isNotNull();
                String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(MigrationFiles.lfBytes(in.readAllBytes())));
                assertThat(sha).as(e.getKey()).isEqualTo(e.getValue());
            }
        }
    }

    // ------------------------------------------------------------------ agent_runs.token_budget

    @Test
    void part7AndPart8InsertsStillWorkWithoutTokenBudget() {
        UUID review = insertRun(null);
        assertThat(jdbc.queryForObject("SELECT token_budget FROM agent_runs WHERE id = ?", Integer.class, review)).isNull();

        // Part 8 ACTION run from a COMPLETED review (its INSERT does not name token_budget either)
        jdbc.update("UPDATE agent_runs SET status = 'RUNNING', worker_id = 'w', lease_expires_at = now() + interval '1 minute'"
                + " WHERE id = ?", review);
        jdbc.update("UPDATE agent_runs SET status = 'COMPLETED', finished_at = now(), lease_expires_at = NULL WHERE id = ?",
                review);
        UUID action = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, run_kind, max_steps, source_run_id)"
                + " VALUES (?, ?, ?, 'act', 3, 'QUEUED', 'ACTION', 2, ?)", action, user, repo, review);
        assertThat(jdbc.queryForObject("SELECT run_kind || ':' || coalesce(token_budget::text, 'null') FROM agent_runs"
                + " WHERE id = ?", String.class, action)).isEqualTo("ACTION:null");
    }

    @Test
    void validTokenBudgetsAreAcceptedAndInvalidOnesRejected() {
        for (int ok : new int[]{8000, 60_000, 1_000_000}) {
            UUID id = insertRun(ok);
            assertThat(jdbc.queryForObject("SELECT token_budget FROM agent_runs WHERE id = ?", Integer.class, id))
                    .as(String.valueOf(ok)).isEqualTo(ok);
        }
        for (int bad : new int[]{7999, 3000, 1500, 0, -1, 1_000_001, Integer.MAX_VALUE}) {
            rejects(CHECK, () -> insertRun(bad));
        }
        UUID id = insertRun(8000);
        rejects(CHECK, () -> jdbc.update("UPDATE agent_runs SET token_budget = 7999 WHERE id = ?", id));
        rejects(CHECK, () -> jdbc.update("UPDATE agent_runs SET token_budget = 1 WHERE id = ?", id));
        assertThat(jdbc.update("UPDATE agent_runs SET token_budget = NULL WHERE id = ?", id)).isEqualTo(1);
    }

    // ------------------------------------------------------------------ answer_cache

    @Test
    void cacheInsertLookupUpdateAndExpiration() throws Exception {
        long r = newRepo(user);
        String a = vector(0);
        String b = vector(1);
        assertThat(store(r, SHA1, hash(1), GUARD, a, answerJson("first", "gpt-5.4-mini"), "gpt-5.4-mini", 3600)).isEqualTo(1);
        assertThat(store(r, SHA1, hash(2), GUARD, b, answerJson("second", null), null, 3600)).isEqualTo(1);
        // same question again at the same commit is one row (upsert), never a duplicate
        rejects(UNIQUE, () -> insertRaw(r, SHA1, hash(1), GUARD, a, answerJson("dup", null), null));

        // lookup: nearest row of the same repository, commit and guard
        Map<String, Object> hit = jdbc.queryForMap(LOOKUP, a, r, SHA1, GUARD, a);
        assertThat(((Number) hit.get("distance")).doubleValue()).isLessThan(1e-6);
        assertThat(json.readTree((String) hit.get("answer_json")).get("answer").asString()).isEqualTo("first");
        assertThat(jdbc.queryForMap(LOOKUP, b, r, SHA1, GUARD, b).get("answer_json").toString()).contains("second");
        // other guard, other commit or other repository: no row
        assertThat(jdbc.queryForList(LOOKUP, a, r, SHA1, GUARD_OTHER, a)).isEmpty();
        assertThat(jdbc.queryForList(LOOKUP, a, r, SHA1_OTHER, GUARD, a)).isEmpty();
        assertThat(jdbc.queryForList(LOOKUP, a, repo, SHA1, GUARD, a)).isEmpty();

        // hit counter
        long id = ((Number) hit.get("id")).longValue();
        jdbc.update(HIT, id);
        jdbc.update(HIT, id);
        assertThat(jdbc.queryForObject("SELECT hits FROM answer_cache WHERE id = ?", Integer.class, id)).isEqualTo(2);
        rejects(CHECK, () -> jdbc.update("UPDATE answer_cache SET hits = -1 WHERE id = ?", id));

        // update through the upsert: new answer, model and expiry, same row
        assertThat(store(r, SHA1, hash(1), GUARD, a, answerJson("first, revised", "gpt-5.4-nano"), "gpt-5.4-nano", 60))
                .isEqualTo(1);
        Map<String, Object> row = jdbc.queryForMap("SELECT id, model, answer_json::text AS j FROM answer_cache"
                + " WHERE repo_id = ? AND commit_sha = ? AND question_hash = ?", r, SHA1, hash(1));
        assertThat(((Number) row.get("id")).longValue()).isEqualTo(id);
        assertThat(row.get("model")).isEqualTo("gpt-5.4-nano");
        assertThat(row.get("j").toString()).contains("first, revised");

        // expiration: an expired row is never returned and is pruned; so are rows of an older commit
        store(r, SHA1, hash(3), GUARD, vector(2), answerJson("short-lived", null), null, 0.5);
        store(r, SHA1_OTHER, hash(4), GUARD, a, answerJson("old commit", null), null, 3600);
        Thread.sleep(800);
        assertThat(jdbc.queryForList(LOOKUP, vector(2), r, SHA1, GUARD, vector(2)))
                .noneMatch(m -> m.get("answer_json").toString().contains("short-lived"));
        assertThat(jdbc.update(PRUNE, r, SHA1)).isEqualTo(2);   // the expired row + the old-commit row
        assertThat(jdbc.queryForList("SELECT question_hash FROM answer_cache WHERE repo_id = ? ORDER BY 1", String.class, r))
                .containsExactly(hash(1), hash(2));
        rejects(CHECK, () -> jdbc.update("""
                INSERT INTO answer_cache (repo_id, commit_sha, question_hash, guard_hash, question_embedding, answer_json, expires_at)
                VALUES (?, ?, ?, ?, ?::vector, ?::jsonb, now() - interval '1 second')""",
                r, SHA1, hash(9), GUARD, a, answerJson("x", null)));

        // SHA-1 only: a 64-character (SHA-256) commit id is rejected, by the column length before the CHECK
        rejects(TOO_LONG, () -> store(r, SHA256_COMMIT, hash(5), GUARD, a, answerJson("sha256 repo", null), null, 3600));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM answer_cache WHERE repo_id = ? AND question_hash = ?",
                Integer.class, r, hash(5))).isZero();
    }

    @Test
    void invalidHashFormatsAreRejected() {
        long r = newRepo(user);
        String v = vector(0);
        String ok = answerJson("ok", null);
        // up to 40 characters but not 40 lower-case hex: the format CHECK
        for (String commit : new String[]{"A".repeat(40), "a".repeat(39), "g".repeat(40), "", " " + "a".repeat(39)}) {
            rejects(CHECK, () -> insertRaw(r, commit, hash(1), GUARD, v, ok, null));
        }
        // longer than 40 (including a SHA-256 id): VARCHAR(40) refuses it before the CHECK
        for (String commit : new String[]{"a".repeat(41), "a".repeat(63), SHA256_COMMIT, "a".repeat(40) + "\n"}) {
            rejects(TOO_LONG, () -> insertRaw(r, commit, hash(1), GUARD, v, ok, null));
        }
        for (String h : new String[]{"F".repeat(64), "z".repeat(64), " ".repeat(64)}) {
            rejects(CHECK, () -> insertRaw(r, SHA1, h, GUARD, v, ok, null));
            rejects(CHECK, () -> insertRaw(r, SHA1, hash(2), h, v, ok, null));
        }
        // CHAR(64) refuses longer values before the CHECK (string data right truncation)
        rejects("22001", () -> insertRaw(r, SHA1, "a".repeat(65), GUARD, v, ok, null));
        // a shorter value is blank-padded by CHAR(64), so the hex check rejects it
        rejects(CHECK, () -> insertRaw(r, SHA1, "a".repeat(63), GUARD, v, ok, null));
        rejects(CHECK, () -> insertRaw(r, SHA1, hash(3), GUARD, v, ok, "   "));
        rejects(DIMENSION, () -> insertRaw(r, SHA1, hash(4), GUARD, "[0.1,0.2]", ok, null));
        rejects(FK, () -> insertRaw(987_654_321L, SHA1, hash(5), GUARD, v, ok, null));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM answer_cache WHERE repo_id = ?", Integer.class, r)).isZero();
    }

    @Test
    void answerJsonMustHaveTheCachedAnswerStructure() {
        long r = newRepo(user);
        String v = vector(0);
        AtomicLong n = new AtomicLong(100);

        // what the application actually writes: model as a string, as JSON null, or (other mappers) absent
        insertRaw(r, SHA1, hash(n.incrementAndGet()), GUARD, v, answerJson("with model", "gpt-5.4-mini"), "gpt-5.4-mini");
        insertRaw(r, SHA1, hash(n.incrementAndGet()), GUARD, v, answerJson("null model", null), null);
        assertThat(answerJson("null model", null)).contains("\"model\":null");
        insertRaw(r, SHA1, hash(n.incrementAndGet()), GUARD, v,
                "{\"answer\":\"no model key\",\"found\":true,\"grounded\":false,\"citations\":[]}", null);

        String[] bad = {
                "[]",
                "\"text\"",
                "{\"found\":true,\"grounded\":true,\"citations\":[]}",                               // no answer
                "{\"answer\":null,\"found\":true,\"grounded\":true,\"citations\":[]}",
                "{\"answer\":\"a\",\"found\":\"true\",\"grounded\":true,\"citations\":[]}",          // found as text
                "{\"answer\":\"a\",\"found\":true,\"citations\":[]}",                                 // no grounded
                "{\"answer\":\"a\",\"found\":true,\"grounded\":1,\"citations\":[]}",
                "{\"answer\":\"a\",\"found\":true,\"grounded\":true}",                                // no citations
                "{\"answer\":\"a\",\"found\":true,\"grounded\":true,\"citations\":{}}",
                "{\"answer\":\"a\",\"found\":true,\"grounded\":true,\"citations\":[1]}",              // not an object
                "{\"answer\":\"a\",\"found\":true,\"grounded\":true,\"citations\":[{},\"x\"]}",
                "{\"answer\":\"a\",\"found\":true,\"grounded\":true,\"citations\":[],\"model\":5}",
        };
        for (String j : bad) {
            rejects(CHECK, () -> insertRaw(r, SHA1, hash(n.incrementAndGet()), GUARD, v, j, null));
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM answer_cache WHERE repo_id = ?", Integer.class, r)).isEqualTo(3);
    }

    @Test
    void deletingARepositoryCascadesToItsCacheButAgentHistoryStillRestricts() {
        long r = newRepo(user);
        store(r, SHA1, hash(1), GUARD, vector(0), answerJson("one", null), null, 3600);
        store(r, SHA1, hash(2), GUARD, vector(1), answerJson("two", null), null, 3600);
        long other = newRepo(user);
        store(other, SHA1, hash(1), GUARD, vector(0), answerJson("kept", null), null, 3600);

        assertThat(jdbc.update("DELETE FROM repos WHERE id = ?", r)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM answer_cache WHERE repo_id = ?", Integer.class, r)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM answer_cache WHERE repo_id = ?", Integer.class, other))
                .isEqualTo(1);

        // Part 7: a repository with agent history still cannot be deleted (RESTRICT), cache or not
        long withRuns = newRepo(user);
        store(withRuns, SHA1, hash(1), GUARD, vector(0), answerJson("x", null), null, 3600);
        jdbc.update("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps)"
                + " VALUES (?, ?, ?, 'g', 1, 'QUEUED', 8)", UUID.randomUUID(), user, withRuns);
        rejects(RESTRICT, () -> jdbc.update("DELETE FROM repos WHERE id = ?", withRuns));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM answer_cache WHERE repo_id = ?", Integer.class, withRuns))
                .isEqualTo(1);
    }
}
