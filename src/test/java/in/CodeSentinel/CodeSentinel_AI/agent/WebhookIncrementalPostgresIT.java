package in.CodeSentinel.CodeSentinel_AI.agent;

import in.CodeSentinel.CodeSentinel_AI.indexing.ChunkStore;
import in.CodeSentinel.CodeSentinel_AI.indexing.IndexJob;
import in.CodeSentinel.CodeSentinel_AI.indexing.IndexJobRepository;
import in.CodeSentinel.CodeSentinel_AI.indexing.IndexingQueue;
import in.CodeSentinel.CodeSentinel_AI.indexing.IndexingService;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.CodeChunk;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.EmbeddedChunk;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.SymbolEntry;
import in.CodeSentinel.CodeSentinel_AI.repos.Repo;
import in.CodeSentinel.CodeSentinel_AI.repos.RepoRepository;
import in.CodeSentinel.CodeSentinel_AI.webhook.WebhookDeliveryRepository;
import in.CodeSentinel.CodeSentinel_AI.webhook.WebhookDeliveryRepository.Deferred;
import in.CodeSentinel.CodeSentinel_AI.webhook.WebhookDeliveryRepository.Status;
import jakarta.persistence.EntityManagerFactory;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mockito.Mockito;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.annotation.PersistenceExceptionTranslationPostProcessor;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Part 11 against a REAL PostgreSQL: the V10 schema, {@link WebhookDeliveryRepository}'s SQL, {@link ChunkStore}
 * incremental replacement and counting, and the active-job unique index as production hits it (Spring Data JPA +
 * Hibernate + Spring's exception translation).
 *
 * <p>Same opt-in and safety gates as {@link AgentRunRepositoryPostgresIT}: a single loopback host, a
 * {@code *_migration_test} database that the server confirms, and an EMPTY database before Flyway. Never
 * codesentinel_db. No Spring Boot, no application beans: a minimal Spring context holds only the throw-away
 * datasource, a JPA unit restricted to {@link IndexJob}, a {@link JpaTransactionManager} (as Boot uses with JPA),
 * the real ChunkStore and IndexingService, and mocks for the Redis queue and RepoRepository.
 */
@EnabledIfSystemProperty(named = AgentRunsMigrationIT.URL_PROPERTY, matches = "(?s).*")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WebhookIncrementalPostgresIT {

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
    private static final String ACTIVE_JOB_INDEX = "uq_index_jobs_one_active_per_repo";
    private static final String SHA1 = "1".repeat(40);
    private static final String SHA2 = "2".repeat(40);
    private static final String MODEL = "text-embedding-3-small";

    private final AtomicLong ids = new AtomicLong(110_000);
    private MigrateResult migration;
    private DataSource dataSource;
    private JdbcTemplate jdbc;
    private WebhookDeliveryRepository deliveries;
    private AnnotationConfigApplicationContext spring;
    private ChunkStore chunkStore;
    private IndexingService indexing;
    private IndexJobRepository jobs;
    private IndexingQueue queue;
    private long user;

    // ------------------------------------------------------------------ minimal Spring/JPA slice

    @Configuration
    @EnableTransactionManagement
    @EnableJpaRepositories(basePackageClasses = IndexJobRepository.class, includeFilters = @ComponentScan.Filter(
            type = FilterType.ASSIGNABLE_TYPE, classes = IndexJobRepository.class))
    static class JpaSlice {

        @Bean
        LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource dataSource) {
            LocalContainerEntityManagerFactoryBean f = new LocalContainerEntityManagerFactoryBean();
            f.setDataSource(dataSource);
            f.setManagedTypes(PersistenceManagedTypes.of(IndexJob.class.getName()));
            f.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            f.setJpaPropertyMap(Map.of(
                    // as application.yml: Hibernate must accept the V10 schema for IndexJob
                    "hibernate.hbm2ddl.auto", "validate",
                    "hibernate.physical_naming_strategy",
                    "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy"));
            return f;
        }

        @Bean
        JpaTransactionManager transactionManager(EntityManagerFactory emf) {
            return new JpaTransactionManager(emf);
        }

        @Bean
        static PersistenceExceptionTranslationPostProcessor persistenceExceptionTranslation() {
            return new PersistenceExceptionTranslationPostProcessor();
        }

        @Bean
        JdbcTemplate jdbcTemplate(DataSource dataSource) {
            return new JdbcTemplate(dataSource);
        }

        @Bean
        ChunkStore chunkStore(JdbcTemplate jdbcTemplate) {
            return new ChunkStore(jdbcTemplate);
        }

        @Bean
        IndexingQueue indexingQueue() {
            return Mockito.mock(IndexingQueue.class); // no Redis
        }

        @Bean
        RepoRepository repoRepository() {
            return Mockito.mock(RepoRepository.class);
        }

        @Bean
        IndexingService indexingService(IndexJobRepository jobs, RepoRepository repos, IndexingQueue queue) {
            return new IndexingService(jobs, repos, queue);
        }
    }

    @BeforeAll
    void verifyTargetMigrateAndWire() throws Exception {
        String url = System.getProperty(AgentRunsMigrationIT.URL_PROPERTY);
        AgentRunsMigrationIT.TestDatabase target = AgentRunsMigrationIT.validateUrl(url);
        String dbUser = AgentRunsMigrationIT.requireUser(System.getProperty(AgentRunsMigrationIT.USER_PROPERTY));
        String password = System.getenv(AgentRunsMigrationIT.PASSWORD_ENV);
        DriverManagerDataSource ds = new DriverManagerDataSource(url);
        ds.setConnectionProperties(AgentRunsMigrationIT.connectionProperties(dbUser, password));
        try (Connection probe = ds.getConnection()) {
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
        migration = Flyway.configure().dataSource(ds).locations("classpath:db/migration")
                .cleanDisabled(true).load().migrate();
        dataSource = ds;
        jdbc = new JdbcTemplate(ds);
        deliveries = new WebhookDeliveryRepository(jdbc);

        spring = new AnnotationConfigApplicationContext();
        spring.registerBean("dataSource", DataSource.class, () -> ds);
        spring.register(JpaSlice.class);
        spring.refresh();
        chunkStore = spring.getBean(ChunkStore.class);
        indexing = spring.getBean(IndexingService.class);
        jobs = spring.getBean(IndexJobRepository.class);
        queue = spring.getBean(IndexingQueue.class);

        long n = ids.incrementAndGet();
        user = jdbc.queryForObject("INSERT INTO users (github_id, login) VALUES (?, ?) RETURNING id", Long.class,
                n, "user" + n);
    }

    @AfterAll
    void closeSpring() {
        if (spring != null) {
            spring.close();
        }
    }

    @BeforeEach
    void resetQueueMock() {
        Mockito.reset(queue);
    }

    // ------------------------------------------------------------------ helpers

    private long newRepo(String indexedSha) {
        long n = ids.incrementAndGet();
        return jdbc.queryForObject("""
                INSERT INTO repos (user_id, github_repo_id, full_name, default_branch, is_private, status, last_indexed_sha)
                VALUES (?, ?, 'o/r', 'main', false, 'READY', ?) RETURNING id""", Long.class, user, n, indexedSha);
    }

    private Repo repoEntity(long id, String indexedSha) {
        Repo r = new Repo(user, 555L, "o/r", "main", false);
        ReflectionTestUtils.setField(r, "id", id);
        r.markReady(indexedSha);
        return r;
    }

    private static float[] vector(int dimensions, float value) {
        float[] v = new float[dimensions];
        Arrays.fill(v, value);
        return v;
    }

    private static EmbeddedChunk chunk(String path, int startLine) {
        CodeChunk c = new CodeChunk(path, "java", "METHOD", "m" + startLine, startLine, startLine + 2, "void m(){}");
        return new EmbeddedChunk(c, "h".repeat(64), vector(1536, 0.01f));
    }

    private static SymbolEntry symbol(String name, String path) {
        return new SymbolEntry(name, "CLASS", null, path, 1, "class " + name);
    }

    /** file_path -> commit_sha of every chunk, sorted, for before/after comparisons. */
    private List<String> chunkState(long repoId) {
        return jdbc.queryForList("SELECT file_path || '@' || commit_sha FROM code_chunks WHERE repo_id = ?"
                + " ORDER BY file_path, start_line", String.class, repoId);
    }

    private List<String> symbolState(long repoId) {
        return jdbc.queryForList("SELECT name || '@' || file_path FROM symbols WHERE repo_id = ? ORDER BY name",
                String.class, repoId);
    }

    private void seedIndex(long repoId) {
        chunkStore.replaceRepoIndex(repoId, SHA1, MODEL,
                List.of(chunk("src/A.java", 1), chunk("src/A.java", 10), chunk("src/B.java", 1), chunk("src/C.java", 1)),
                List.of(symbol("A", "src/A.java"), symbol("B", "src/B.java"), symbol("C", "src/C.java")));
    }

    private Map<String, Object> delivery(String id) {
        return jdbc.queryForMap("""
                SELECT status, result, attempts, event, github_repo_id, repo_full_name, ref, after_sha,
                       array_to_string(job_ids, ',') AS jobs, array_to_string(pending_repo_ids, ',') AS pending,
                       processed_at, received_at
                FROM webhook_deliveries WHERE delivery_id = ?""", id);
    }

    private void claim(String id) {
        assertThat(deliveries.claim(id, "push", 555L, "o/r", "refs/heads/main", SHA2)).isTrue();
    }

    private void receivedMinutesAgo(String id, int minutes) {
        jdbc.update("UPDATE webhook_deliveries SET received_at = now() - make_interval(mins => ?) WHERE delivery_id = ?",
                minutes, id);
    }

    private static String sqlState(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException s && s.getSQLState() != null) {
                return s.getSQLState();
            }
        }
        return null;
    }

    // ================================================================== 1. V10 migration

    @Test
    void v1ToV10Applied() {
        assertThat(migration.success).isTrue();
        assertThat(migration.migrationsExecuted)   // Phase O0: was 10 (V10 newest); V11-V13 came in Phases J and K
                .isEqualTo(MigrationFiles.count());
        assertThat(migration.targetSchemaVersion).isEqualTo(MigrationFiles.latestVersion());
        assertThat(jdbc.queryForList("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank",
                String.class)).containsExactlyElementsOf(MigrationFiles.versions().stream().map(String::valueOf).toList());   // Phase O0: was "1".."10"; V11-V13 came in Phases J and K
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).endsWith("_migration_test");
    }

    @Test
    void v10CreatesWebhookDeliveriesWithItsConstraintsAndIndexes() {
        Map<String, String> types = new java.util.HashMap<>();
        jdbc.query("""
                SELECT a.attname, format_type(a.atttypid, a.atttypmod) || CASE WHEN a.attnotnull THEN ' NN' ELSE '' END
                FROM pg_attribute a WHERE a.attrelid = 'webhook_deliveries'::regclass AND a.attnum > 0
                  AND NOT a.attisdropped""", rs -> {
            types.put(rs.getString(1), rs.getString(2));
        });
        assertThat(types).containsExactlyInAnyOrderEntriesOf(Map.ofEntries(
                Map.entry("delivery_id", "character varying(100) NN"),
                Map.entry("event", "character varying(50) NN"),
                Map.entry("github_repo_id", "bigint"),
                Map.entry("repo_full_name", "character varying(200)"),
                Map.entry("ref", "character varying(255)"),
                Map.entry("after_sha", "character varying(40)"),
                Map.entry("status", "character varying(20) NN"),
                Map.entry("result", "character varying(100)"),
                Map.entry("job_ids", "bigint[] NN"),
                Map.entry("pending_repo_ids", "bigint[] NN"),
                Map.entry("attempts", "integer NN"),
                Map.entry("received_at", "timestamp with time zone NN"),
                Map.entry("processed_at", "timestamp with time zone")));

        // PostgreSQL 18+ also stores every NOT NULL as a pg_constraint row (contype 'n'); those are checked above via
        // attnotnull, so only check, primary-key and other constraints are compared here.
        assertThat(jdbc.queryForList("SELECT conname FROM pg_constraint WHERE conrelid = 'webhook_deliveries'::regclass"
                + " AND contype <> 'n' ORDER BY conname", String.class)).containsExactly("chk_webhook_deliveries_attempts",
                "chk_webhook_deliveries_id", "chk_webhook_deliveries_status", "webhook_deliveries_pkey");

        assertThat(jdbc.queryForObject("SELECT indexdef FROM pg_indexes WHERE indexname = 'idx_webhook_deliveries_deferred'",
                String.class)).contains("(received_at)").contains("WHERE").contains("'DEFERRED'");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_indexes WHERE indexname = 'idx_webhook_deliveries_received'",
                Integer.class)).isEqualTo(1);
        // several users may connect the same GitHub repository: the lookup index must not be unique
        assertThat(jdbc.queryForObject("""
                SELECT i.indisunique FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                WHERE c.relname = 'idx_repos_github_repo_id'""", Boolean.class)).isFalse();
    }

    @Test
    void v10ChecksRejectInvalidDeliveryRows() {
        String insert = "INSERT INTO webhook_deliveries (delivery_id, event, status, attempts) VALUES (?, 'push', ?, ?)";
        assertThatThrownBy(() -> jdbc.update(insert, "chk-1", "BOGUS", 1))
                .satisfies(e -> assertThat(sqlState(e)).isEqualTo("23514"));
        assertThatThrownBy(() -> jdbc.update(insert, "", "RECEIVED", 1))
                .satisfies(e -> assertThat(sqlState(e)).isEqualTo("23514"));
        assertThatThrownBy(() -> jdbc.update(insert, "chk-2", "RECEIVED", 0))
                .satisfies(e -> assertThat(sqlState(e)).isEqualTo("23514"));
        jdbc.update("INSERT INTO webhook_deliveries (delivery_id, event, status) VALUES ('defaults', 'push', 'RECEIVED')");
        assertThat(delivery("defaults")).containsEntry("attempts", 1).containsEntry("jobs", "").containsEntry("pending", "");
        jdbc.update("DELETE FROM webhook_deliveries WHERE delivery_id = 'defaults'");
    }

    @Test
    void v10IndexJobColumnsDefaultForOldRowsAndAreChecked() {
        long repo = newRepo(SHA1);
        // a pre-Part-11 style insert that does not name the new columns
        long job = jdbc.queryForObject("INSERT INTO index_jobs (repo_id, user_id, status) VALUES (?, ?, 'DONE') RETURNING id",
                Long.class, repo, user);
        assertThat(jdbc.queryForMap("SELECT mode, trigger_source, base_sha, removed_files FROM index_jobs WHERE id = ?", job))
                .containsEntry("mode", "FULL").containsEntry("trigger_source", "MANUAL")
                .containsEntry("removed_files", 0).containsEntry("base_sha", null);

        for (String bad : new String[]{"mode = 'PARTIAL'", "trigger_source = 'CRON'", "removed_files = -1"}) {
            assertThatThrownBy(() -> jdbc.update("UPDATE index_jobs SET " + bad + " WHERE id = ?", job))
                    .as(bad).satisfies(e -> assertThat(sqlState(e)).isEqualTo("23514"));
        }
    }

    @Test
    void hibernateAcceptsTheIndexJobMappingAndRoundTripsTheNewFields() {
        // The slice uses hbm2ddl=validate like application.yml, so reaching here means the mapping matches V10.
        long repo = newRepo(SHA1);
        IndexJob saved = jobs.saveAndFlush(IndexJob.incremental(repo, user, SHA1));
        jdbc.update("UPDATE index_jobs SET status = 'DONE' WHERE id = ?", saved.getId());
        IndexJob read = jobs.findById(saved.getId()).orElseThrow();

        assertThat(read.isIncremental()).isTrue();
        assertThat(read.isWebhookTriggered()).isTrue();
        assertThat(read.getBaseSha()).isEqualTo(SHA1);
        assertThat(read.getRemovedFiles()).isZero();
    }

    // ================================================================== 3. WebhookDeliveryRepository

    @Test
    void aNewDeliveryIsClaimedOnceWithItsRoutingFacts() {
        jdbc.update("DELETE FROM webhook_deliveries");
        assertThat(deliveries.claim("c-new", "push", 555L, "o/r", "r".repeat(300), SHA2)).isTrue();

        Map<String, Object> row = delivery("c-new");
        assertThat(row).containsEntry("status", "RECEIVED").containsEntry("attempts", 1)
                .containsEntry("event", "push").containsEntry("github_repo_id", 555L)
                .containsEntry("repo_full_name", "o/r").containsEntry("after_sha", SHA2)
                .containsEntry("result", null).containsEntry("processed_at", null);
        assertThat((String) row.get("ref")).hasSize(255); // cut to the column limit instead of failing
    }

    @Test
    void anyNonFailedDeliveryIsADuplicateAndIsLeftUntouched() {
        jdbc.update("DELETE FROM webhook_deliveries");
        for (Status status : new Status[]{Status.QUEUED, Status.DEFERRED, Status.IGNORED}) {
            String id = "dup-" + status;
            claim(id);
            deliveries.finish(id, status, "first", List.of(7L), List.of(9L));
            Map<String, Object> before = delivery(id);

            assertThat(deliveries.claim(id, "push", 999L, "x/y", "refs/heads/other", SHA1)).as(id).isFalse();

            assertThat(delivery(id)).as(id).isEqualTo(before);
        }
    }

    @Test
    void aFailedDeliveryCanBeReclaimedAndIsReset() {
        jdbc.update("DELETE FROM webhook_deliveries");
        claim("re-1");
        deliveries.finish("re-1", Status.FAILED, "IllegalStateException", List.of(3L), List.of(4L));
        receivedMinutesAgo("re-1", 10);

        assertThat(deliveries.claim("re-1", "push", 556L, "o/r2", "refs/heads/main", SHA1)).isTrue();

        Map<String, Object> row = delivery("re-1");
        assertThat(row).containsEntry("status", "RECEIVED").containsEntry("attempts", 2)
                .containsEntry("result", null).containsEntry("jobs", "").containsEntry("pending", "")
                .containsEntry("processed_at", null).containsEntry("github_repo_id", 556L)
                .containsEntry("repo_full_name", "o/r2").containsEntry("after_sha", SHA1);
        assertThat(jdbc.queryForObject("SELECT received_at > now() - interval '1 minute' FROM webhook_deliveries"
                + " WHERE delivery_id = 're-1'", Boolean.class)).isTrue();

        deliveries.finish("re-1", Status.FAILED, "again", List.of(), List.of());
        assertThat(deliveries.claim("re-1", "push", 556L, "o/r2", "refs/heads/main", SHA1)).isTrue();
        assertThat(delivery("re-1")).containsEntry("attempts", 3);
    }

    @Test
    void concurrentClaimsOfOneDeliveryLetExactlyOneThrough() throws Exception {
        jdbc.update("DELETE FROM webhook_deliveries");
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                Callable<Boolean> c = () -> {
                    start.await();
                    return deliveries.claim("race-1", "push", 555L, "o/r", "refs/heads/main", SHA2);
                };
                results.add(pool.submit(c));
            }
            start.countDown();
            int winners = 0;
            for (Future<Boolean> f : results) {
                winners += f.get(30, TimeUnit.SECONDS) ? 1 : 0;
            }
            assertThat(winners).isEqualTo(1);
            assertThat(delivery("race-1")).containsEntry("attempts", 1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void finishRecordsTheOutcomeAndRejectsUnknownOrNonFinalStates() {
        jdbc.update("DELETE FROM webhook_deliveries");
        claim("fin-1");

        deliveries.finish("fin-1", Status.DEFERRED, "x".repeat(150), Arrays.asList(3L, 3L, null, 4L), List.of(9L, 9L));

        Map<String, Object> row = delivery("fin-1");
        assertThat(row).containsEntry("status", "DEFERRED").containsEntry("jobs", "3,4").containsEntry("pending", "9");
        assertThat((String) row.get("result")).hasSize(100);
        assertThat(row.get("processed_at")).isNotNull();

        assertThatThrownBy(() -> deliveries.finish("nope", Status.QUEUED, "x", List.of(), List.of()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> deliveries.finish("fin-1", Status.RECEIVED, "x", List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void findDeferredReturnsOnlyDeferredRowsOldestFirstUpToTheLimit() {
        jdbc.update("DELETE FROM webhook_deliveries");
        String[][] rows = {
                {"def-new", "DEFERRED", "1"},
                {"def-oldest", "DEFERRED", "40"},
                {"def-mid", "DEFERRED", "20"},
                {"queued-older", "QUEUED", "60"},
                {"failed-older", "FAILED", "50"},
        };
        for (String[] r : rows) {
            claim(r[0]);
            deliveries.finish(r[0], Status.valueOf(r[1]), "x", List.of(), List.of(100L, 200L));
            receivedMinutesAgo(r[0], Integer.parseInt(r[2]));
        }

        List<Deferred> two = deliveries.findDeferred(2);
        assertThat(two).extracting(Deferred::deliveryId).containsExactly("def-oldest", "def-mid");
        assertThat(two.get(0).pendingRepoIds()).containsExactly(100L, 200L);

        assertThat(deliveries.findDeferred(50)).extracting(Deferred::deliveryId)
                .containsExactly("def-oldest", "def-mid", "def-new");
        assertThatThrownBy(() -> deliveries.findDeferred(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void resolveDeferredMovesToDeferredQueuedOrIgnoredAndOnlyTouchesDeferredRows() {
        jdbc.update("DELETE FROM webhook_deliveries");
        for (String id : new String[]{"rs-pending", "rs-queued", "rs-ignored", "rs-notdeferred"}) {
            claim(id);
            deliveries.finish(id, id.equals("rs-notdeferred") ? Status.QUEUED : Status.DEFERRED, "x",
                    List.of(1L), List.of(10L, 11L));
        }

        deliveries.resolveDeferred("rs-pending", List.of(11L), List.of(2L));
        deliveries.resolveDeferred("rs-queued", List.of(), List.of(2L, 3L));
        deliveries.resolveDeferred("rs-ignored", List.of(), List.of());
        Map<String, Object> untouchedBefore = delivery("rs-notdeferred");
        deliveries.resolveDeferred("rs-notdeferred", List.of(), List.of(99L));

        assertThat(delivery("rs-pending")).containsEntry("status", "DEFERRED")
                .containsEntry("result", "index job active").containsEntry("pending", "11").containsEntry("jobs", "1,2");
        assertThat(delivery("rs-queued")).containsEntry("status", "QUEUED")
                .containsEntry("result", "incremental re-index").containsEntry("pending", "").containsEntry("jobs", "1,2,3");
        assertThat(delivery("rs-ignored")).containsEntry("status", "IGNORED")
                .containsEntry("result", "no connected indexed repositories remain").containsEntry("jobs", "1");
        assertThat(delivery("rs-notdeferred")).isEqualTo(untouchedBefore);
    }

    @Test
    void purgeOlderThanDeletesOnlyRowsPastTheRetention() {
        jdbc.update("DELETE FROM webhook_deliveries");
        claim("p-old");
        claim("p-recent");
        claim("p-now");
        receivedMinutesAgo("p-old", 120);
        receivedMinutesAgo("p-recent", 30);

        assertThat(deliveries.purgeOlderThan(Duration.ofHours(1))).isEqualTo(1);

        assertThat(jdbc.queryForList("SELECT delivery_id FROM webhook_deliveries ORDER BY delivery_id", String.class))
                .containsExactly("p-now", "p-recent");
        assertThatThrownBy(() -> deliveries.purgeOlderThan(Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * KNOWN LIMITATION (documented, not fixed): claim() only re-claims FAILED rows. If the process dies after
     * claiming (RECEIVED) and before finish(), every GitHub redelivery of that id is answered "duplicate" and the
     * push is not processed, until the row is purged by retention. Pushes are not lost for good only because the
     * next push to the branch diffs from the indexed commit to the new head anyway.
     */
    @Test
    void aDeliveryLeftInReceivedByACrashIsTreatedAsADuplicateUntilPurged() {
        jdbc.update("DELETE FROM webhook_deliveries");
        claim("crash-1");
        // ... process crashes here: finish() never runs ...
        receivedMinutesAgo("crash-1", 30);

        assertThat(deliveries.claim("crash-1", "push", 555L, "o/r", "refs/heads/main", SHA2))
                .as("GitHub redelivery after the crash").isFalse();
        assertThat(delivery("crash-1")).containsEntry("status", "RECEIVED").containsEntry("attempts", 1);
        assertThat(deliveries.findDeferred(50)).isEmpty(); // the sweeper does not see it either

        // only retention removes it; then the id can be claimed again
        assertThat(deliveries.purgeOlderThan(Duration.ofMinutes(10))).isEqualTo(1);
        assertThat(deliveries.claim("crash-1", "push", 555L, "o/r", "refs/heads/main", SHA2)).isTrue();
    }

    // ================================================================== 4. ChunkStore.replaceFiles

    @Test
    void replaceFilesSwapsOnlyTouchedPathsAndAdvancesTheRest() {
        long repo = newRepo(SHA1);
        seedIndex(repo);

        chunkStore.replaceFiles(repo, SHA2, MODEL, List.of("src/A.java", "src/C.java"),
                List.of(chunk("src/A.java", 5)), List.of(symbol("A2", "src/A.java")));

        assertThat(chunkState(repo)).containsExactly("src/A.java@" + SHA2, "src/B.java@" + SHA2);
        assertThat(symbolState(repo)).containsExactly("A2@src/A.java", "B@src/B.java");
    }

    @Test
    void replaceFilesIsAtomicAFailedInsertRollsBackTheDeletes() {
        long repo = newRepo(SHA1);
        seedIndex(repo);
        List<String> chunksBefore = chunkState(repo);
        List<String> symbolsBefore = symbolState(repo);
        EmbeddedChunk wrongDimensions = new EmbeddedChunk(
                new CodeChunk("src/A.java", "java", "METHOD", "m", 1, 2, "x"), "h".repeat(64), vector(3, 1f));

        // deletes run first, then the insert fails (vector(1536) column)
        assertThatThrownBy(() -> chunkStore.replaceFiles(repo, SHA2, MODEL, List.of("src/A.java", "src/C.java"),
                List.of(wrongDimensions), List.of(symbol("A2", "src/A.java"))))
                .isInstanceOf(DataAccessException.class);

        assertThat(chunkState(repo)).isEqualTo(chunksBefore);
        assertThat(symbolState(repo)).isEqualTo(symbolsBefore);
        assertThat(chunkState(repo)).allMatch(s -> s.endsWith("@" + SHA1));
    }

    @Test
    void controlWithoutTheTransactionalProxyTheSameFailureWouldLeaveAPartialIndex() {
        // Proves the atomicity test above is meaningful: it is the Spring transaction that protects the index.
        long repo = newRepo(SHA1);
        seedIndex(repo);
        ChunkStore unproxied = new ChunkStore(jdbc);
        EmbeddedChunk wrongDimensions = new EmbeddedChunk(
                new CodeChunk("src/A.java", "java", "METHOD", "m", 1, 2, "x"), "h".repeat(64), vector(3, 1f));

        assertThatThrownBy(() -> unproxied.replaceFiles(repo, SHA2, MODEL, List.of("src/A.java", "src/C.java"),
                List.of(wrongDimensions), List.of())).isInstanceOf(DataAccessException.class);

        assertThat(chunkState(repo)).containsExactly("src/B.java@" + SHA1); // A and C were deleted, not restored
    }

    @Test
    void replaceFilesWithNothingTouchedOnlyAdvancesTheCommit() {
        long repo = newRepo(SHA1);
        seedIndex(repo);

        chunkStore.replaceFiles(repo, SHA2, MODEL, List.of(), List.of(), List.of());

        assertThat(chunkState(repo)).hasSize(4).allMatch(s -> s.endsWith("@" + SHA2));
        assertThat(symbolState(repo)).hasSize(3);
    }

    @Test
    void replaceFilesNeverTouchesAnotherRepository() {
        long repo = newRepo(SHA1);
        long other = newRepo(SHA1);
        seedIndex(repo);
        seedIndex(other);
        List<String> otherChunks = chunkState(other);
        List<String> otherSymbols = symbolState(other);

        chunkStore.replaceFiles(repo, SHA2, MODEL, List.of("src/A.java"), List.of(), List.of());

        assertThat(chunkState(other)).isEqualTo(otherChunks);
        assertThat(symbolState(other)).isEqualTo(otherSymbols);
    }

    // ================================================================== 5. countIndexedFiles

    @Test
    void countIndexedFilesCountsDistinctFilesPerRepository() {
        long repo = newRepo(SHA1);
        long other = newRepo(SHA1);
        seedIndex(repo); // A (2 chunks), B, C
        chunkStore.replaceRepoIndex(other, SHA1, MODEL, List.of(chunk("src/A.java", 1), chunk("src/Z.java", 1)), List.of());

        assertThat(chunkStore.countIndexedFiles(repo)).isEqualTo(3);
        assertThat(chunkStore.countIndexedFiles(other)).isEqualTo(2);
        assertThat(chunkStore.countIndexedFiles(repo, List.of("src/A.java", "src/A.java", "src/B.java"))).isEqualTo(2);
        assertThat(chunkStore.countIndexedFiles(repo, Arrays.asList("src/A.java", null, "src/Missing.java"))).isEqualTo(1);
        assertThat(chunkStore.countIndexedFiles(repo, List.of("src/Z.java"))).isZero(); // other repo's file
        assertThat(chunkStore.countIndexedFiles(repo, List.of())).isZero();
        assertThat(chunkStore.countIndexedFiles(newRepo(SHA1))).isZero();
    }

    @Test
    void knownLimitationAFileWithoutChunksIsNotCounted() {
        // countIndexedFiles reads code_chunks, so an indexed file that produced no chunks (blank source) is invisible.
        long repo = newRepo(SHA1);
        chunkStore.replaceRepoIndex(repo, SHA1, MODEL, List.of(chunk("src/A.java", 1)),
                List.of(symbol("Blank", "src/Blank.java")));

        assertThat(chunkStore.countIndexedFiles(repo)).isEqualTo(1);
        assertThat(chunkStore.countIndexedFiles(repo, List.of("src/Blank.java"))).isZero();
    }

    // ================================================================== 6. active-job unique index

    @Test
    void theRealUniqueViolationReachesTheServiceAsTheNamedActiveJobIndex() {
        long repo = newRepo(SHA1);
        jobs.saveAndFlush(new IndexJob(repo, user));

        Throwable thrown = null;
        try {
            jobs.saveAndFlush(IndexJob.incremental(repo, user, SHA1));
        } catch (RuntimeException e) {
            thrown = e;
        }

        assertThat(thrown).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(sqlState(thrown)).isEqualTo("23505");
        org.hibernate.exception.ConstraintViolationException cve = null;
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            if (t instanceof org.hibernate.exception.ConstraintViolationException c) {
                cve = c;
                break;
            }
        }
        assertThat(cve).as("Hibernate ConstraintViolationException in the cause chain").isNotNull();
        assertThat(cve.getConstraintName()).as("constraint name extracted by Hibernate").isEqualTo(ACTIVE_JOB_INDEX);
    }

    @Test
    void startIncrementalQueuesOnceThenReportsTheRepositoryAsBusy() {
        long repo = newRepo(SHA1);
        Repo entity = repoEntity(repo, SHA1);

        Optional<IndexJob> first = indexing.startIncremental(entity);
        Optional<IndexJob> second = indexing.startIncremental(entity);

        assertThat(first).isPresent();
        assertThat(second).isEmpty();
        verify(queue, times(1)).enqueue(first.get().getId());
        verify(queue, times(1)).enqueue(anyLong());
        assertThat(jdbc.queryForMap("""
                SELECT status, mode, trigger_source, base_sha FROM index_jobs
                WHERE repo_id = ? AND status IN ('QUEUED', 'RUNNING')""", repo))
                .containsEntry("status", "QUEUED").containsEntry("mode", "INCREMENTAL")
                .containsEntry("trigger_source", "WEBHOOK").containsEntry("base_sha", SHA1);
        assertThat(jdbc.queryForObject("SELECT status FROM repos WHERE id = ?", String.class, repo)).isEqualTo("READY");
    }

    @Test
    void aManualJobAlsoBlocksAWebhookJob() {
        long repo = newRepo(SHA1);
        jobs.saveAndFlush(new IndexJob(repo, user)); // QUEUED manual job

        assertThat(indexing.startIncremental(repoEntity(repo, SHA1))).isEmpty();
        verify(queue, never()).enqueue(anyLong());
    }

    @Test
    void finishedJobsDoNotBlockANewIncrementalJob() {
        long repo = newRepo(SHA1);
        Repo entity = repoEntity(repo, SHA1);
        for (String finished : new String[]{"DONE", "FAILED"}) {
            IndexJob j = indexing.startIncremental(entity).orElseThrow();
            jdbc.update("UPDATE index_jobs SET status = ?, finished_at = now() WHERE id = ?", finished, j.getId());
        }

        assertThat(indexing.startIncremental(entity)).isPresent();
        verify(queue, times(3)).enqueue(anyLong());
    }

    @Test
    void aForeignKeyViolationIsRethrownNotTreatedAsBusy() {
        Repo missing = repoEntity(987_654_321L, SHA1); // no such repos row

        assertThatThrownBy(() -> indexing.startIncremental(missing))
                .isInstanceOf(DataIntegrityViolationException.class)
                .satisfies(e -> assertThat(sqlState(e)).isEqualTo("23503"));
        verify(queue, never()).enqueue(anyLong());
    }
}
