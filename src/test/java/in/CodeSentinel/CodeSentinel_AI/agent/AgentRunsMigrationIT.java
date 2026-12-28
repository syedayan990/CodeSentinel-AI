package in.CodeSentinel.CodeSentinel_AI.agent;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Applies V1–V5 to an EMPTY, DISPOSABLE, LOCAL PostgreSQL database and checks the V5 agent schema.
 *
 * <p>The outer class only tests the safety guards (pure logic, no connection). The database tests in
 * {@link DisposableDatabase} are opt-in: they run only when {@code -Dcodesentinel.migration.test.url}
 * is set. Before Flyway is invoked they require, in order:
 * <ol>
 *   <li>a URL of exactly the form {@code jdbc:postgresql://HOST[:PORT]/NAME_migration_test}, with HOST
 *       one of {@code localhost}, {@code 127.0.0.1} or {@code [::1]}, and no query, options, fragment,
 *       credentials, extra hosts or encoded characters;</li>
 *   <li>an explicit, nonblank user ({@code -Dcodesentinel.migration.test.user}); the optional password
 *       comes only from the environment variable {@code CODESENTINEL_MIGRATION_TEST_PASSWORD};</li>
 *   <li>that the server actually reached reports that same database name, a loopback address and the
 *       expected port;</li>
 *   <li>that the database contains no user schemas, relations, sequences, functions, types or
 *       extensions (other than the default {@code plpgsql}).</li>
 * </ol>
 * It never uses the application's datasource and never starts Spring. Each test runs in its own
 * transaction that is rolled back. pgvector must be installed (V1).
 *
 * <pre>
 * .\mvnw.cmd -o test "-Dtest=AgentRunsMigrationIT" "-Dsurefire.failIfNoSpecifiedTests=false"
 *     "-Dcodesentinel.migration.test.url=jdbc:postgresql://localhost:55432/codesentinel_migration_test"
 *     "-Dcodesentinel.migration.test.user=..."
 * </pre>
 */
class AgentRunsMigrationIT {

    static final String URL_PROPERTY = "codesentinel.migration.test.url";
    static final String USER_PROPERTY = "codesentinel.migration.test.user";
    static final String PASSWORD_ENV = "CODESENTINEL_MIGRATION_TEST_PASSWORD";

    private static final String JDBC_PREFIX = "jdbc:postgresql://";
    private static final String NAME_SUFFIX = "_migration_test";
    private static final String PROTECTED_DATABASE = "codesentinel_db";
    private static final int DEFAULT_PORT = 5432;
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]");
    private static final Pattern AUTHORITY = Pattern.compile("(localhost|127\\.0\\.0\\.1|\\[::1])(:[0-9]{1,5})?");
    private static final Pattern DATABASE_PATH = Pattern.compile("/[A-Za-z0-9_]+");
    /** Dotted IPv4, or IPv6 (always contains ':'); either form is parsed without a DNS lookup. */
    private static final Pattern IP_LITERAL =
            Pattern.compile("[0-9]{1,3}(\\.[0-9]{1,3}){3}|[0-9A-Fa-f.]*:[0-9A-Fa-f:.]*");

    // ================================================================== safety guards

    /** The validated target: one loopback host, a port and a disposable database name. */
    record TestDatabase(String host, int port, String database) {
    }

    static final class UnsafeTargetException extends IllegalStateException {
        UnsafeTargetException(String reason) {
            super("Refusing migration test target: " + reason);
        }
    }

    private static UnsafeTargetException refuse(String reason) {
        return new UnsafeTargetException(reason);
    }

    /**
     * Validates the URL text without connecting. Error messages name the failed rule only; they never
     * echo the URL, so credentials accidentally embedded in it are not printed.
     */
    static TestDatabase validateUrl(String url) {
        if (url == null || url.isBlank()) {
            throw refuse("no URL given");
        }
        if (!url.startsWith(JDBC_PREFIX)) {
            throw refuse("URL must start with " + JDBC_PREFIX);
        }
        String rest = url.substring(JDBC_PREFIX.length());
        if (rest.indexOf('@') >= 0) {
            throw refuse("URL must not embed credentials");
        }
        if (rest.indexOf(',') >= 0) {
            throw refuse("URL must name exactly one host");
        }
        if (rest.indexOf('?') >= 0) {
            throw refuse("URL must not contain query parameters");
        }
        if (rest.indexOf(';') >= 0) {
            throw refuse("URL must not contain semicolon options");
        }
        if (rest.indexOf('#') >= 0) {
            throw refuse("URL must not contain a fragment");
        }
        if (rest.indexOf('%') >= 0 || rest.indexOf('\\') >= 0 || rest.chars().anyMatch(Character::isWhitespace)) {
            throw refuse("URL must not contain encoded, escaped or whitespace characters");
        }
        URI uri;
        try {
            uri = new URI(url.substring("jdbc:".length()));
        } catch (URISyntaxException e) {
            throw refuse("URL is malformed");
        }
        if (uri.isOpaque() || !"postgresql".equals(uri.getScheme())) {
            throw refuse("URL is malformed");
        }
        if (uri.getRawUserInfo() != null) {
            throw refuse("URL must not embed credentials");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw refuse("URL must not contain query parameters or a fragment");
        }
        String authority = uri.getRawAuthority();
        if (uri.getHost() == null || authority == null
                || !AUTHORITY.matcher(authority.toLowerCase(Locale.ROOT)).matches()) {
            throw refuse("host must be exactly one of localhost, 127.0.0.1 or [::1]");
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (!LOOPBACK_HOSTS.contains(host)) {
            throw refuse("host must be exactly one of localhost, 127.0.0.1 or [::1]");
        }
        int port = uri.getPort() == -1 ? DEFAULT_PORT : uri.getPort();
        if (port < 1 || port > 65_535) {
            throw refuse("port is out of range");
        }
        String path = uri.getRawPath();
        if (path == null || !DATABASE_PATH.matcher(path).matches()) {
            throw refuse("database path must be a single name of letters, digits and underscores");
        }
        String database = path.substring(1);
        requireDisposableName(database);
        return new TestDatabase(host, port, database);
    }

    private static void requireDisposableName(String database) {
        if (database.equalsIgnoreCase(PROTECTED_DATABASE)) {
            throw refuse(PROTECTED_DATABASE + " is never a migration test target");
        }
        if (!database.endsWith(NAME_SUFFIX) || database.length() == NAME_SUFFIX.length()) {
            throw refuse("database name must end in " + NAME_SUFFIX);
        }
    }

    static String requireUser(String user) {
        if (user == null || user.isBlank()) {
            throw refuse("an explicit, nonblank -D" + USER_PROPERTY + " is required");
        }
        return user;
    }

    /**
     * Checks what the server actually reports for the open connection: the same database name, a
     * loopback address (never null, which would mean a Unix socket or an unknown transport) and the
     * expected port. Only IP literals are parsed, so no DNS lookup happens.
     */
    static void verifyServer(TestDatabase expected, String actualDatabase, String actualAddress, Integer actualPort) {
        if (actualDatabase == null || !actualDatabase.equals(expected.database())) {
            throw refuse("connected database does not match the database named in the URL");
        }
        requireDisposableName(actualDatabase);
        if (actualAddress == null || !IP_LITERAL.matcher(actualAddress).matches()) {
            throw refuse("server address is unknown; a loopback TCP connection is required");
        }
        InetAddress address;
        try {
            if (actualAddress.indexOf(':') < 0) {
                // dotted IPv4: build the address from its octets (getByName would treat "999.1.1.1" as a hostname)
                String[] parts = actualAddress.split("\\.");
                byte[] octets = new byte[4];
                for (int i = 0; i < 4; i++) {
                    int v = Integer.parseInt(parts[i]);
                    if (v > 255) {
                        throw refuse("server address is not a valid IP address");
                    }
                    octets[i] = (byte) v;
                }
                address = InetAddress.getByAddress(octets);
            } else {
                address = InetAddress.getByName(actualAddress);   // contains ':', so parsed as an IPv6 literal
            }
        } catch (UnknownHostException e) {
            throw refuse("server address is not a valid IP address");
        }
        if (!address.isLoopbackAddress()) {
            throw refuse("server address is not a loopback address");
        }
        if (actualPort == null || actualPort != expected.port()) {
            throw refuse("server port does not match the port in the URL");
        }
    }

    /** Only the user and, when set, the password from the environment; nothing else. */
    static Properties connectionProperties(String user, String password) {
        Properties p = new Properties();
        p.setProperty("user", user);
        if (password != null) {
            p.setProperty("password", password);
        }
        return p;
    }

    /** User objects of every kind that would mean the database is not a fresh, disposable one. */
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

    // ------------------------------------------------------------------ guard tests (no connection)

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "remote hostname   | jdbc:postgresql://db.example.com:5432/x_migration_test                | host must be exactly one of",
            "remote lookalike  | jdbc:postgresql://localhost.example.com:5432/x_migration_test         | host must be exactly one of",
            "remote IPv4       | jdbc:postgresql://10.0.0.5:5432/x_migration_test                      | host must be exactly one of",
            "other loopback IP | jdbc:postgresql://127.0.0.2:5432/x_migration_test                     | host must be exactly one of",
            "remote IPv6       | jdbc:postgresql://[2001:db8::1]:5432/x_migration_test                 | host must be exactly one of",
            "multiple hosts    | jdbc:postgresql://localhost:55432,localhost:55433/x_migration_test    | exactly one host",
            "remote + local    | jdbc:postgresql://db.example.com:5432,localhost:55432/x_migration_test| exactly one host",
            "query parameter   | jdbc:postgresql://localhost:55432/x_migration_test?PGDBNAME=codesentinel_db | query parameters",
            "query host swap   | jdbc:postgresql://localhost:55432/x_migration_test?PGHOST=db.example.com | query parameters",
            "semicolon options | jdbc:postgresql://localhost:55432/x_migration_test;PGDBNAME=codesentinel_db | semicolon options",
            "fragment          | jdbc:postgresql://localhost:55432/x_migration_test#frag               | fragment",
            "credentials       | jdbc:postgresql://v5test:secret@localhost:55432/x_migration_test      | embed credentials",
            "user only         | jdbc:postgresql://v5test@localhost:55432/x_migration_test             | embed credentials",
            "protected db      | jdbc:postgresql://localhost:5432/codesentinel_db                      | codesentinel_db is never",
            "protected db case | jdbc:postgresql://localhost:5432/CODESENTINEL_DB                      | codesentinel_db is never",
            "wrong db name     | jdbc:postgresql://localhost:55432/codesentinel_test                   | must end in _migration_test",
            "bare suffix       | jdbc:postgresql://localhost:55432/_migration_test                     | must end in _migration_test",
            "suffix not at end | jdbc:postgresql://localhost:55432/x_migration_test_copy               | must end in _migration_test",
            "encoded name      | jdbc:postgresql://localhost:55432/codesentinel%5Fdb                   | encoded",
            "nested path       | jdbc:postgresql://localhost:55432/x_migration_test/extra              | database path",
            "empty path        | jdbc:postgresql://localhost:55432/                                    | database path",
            "no path           | jdbc:postgresql://localhost:55432                                     | database path",
            "no host           | jdbc:postgresql:///x_migration_test                                   | host must be exactly one of",
            "empty port        | jdbc:postgresql://localhost:/x_migration_test                         | host must be exactly one of",
            "port too large    | jdbc:postgresql://localhost:99999/x_migration_test                    | port is out of range",
            "bare IPv6         | jdbc:postgresql://::1:55432/x_migration_test                          | host must be exactly one of",
            "unclosed IPv6     | jdbc:postgresql://[::1:55432/x_migration_test                         | malformed",
            "no // form        | jdbc:postgresql:x_migration_test                                      | must start with",
            "other driver      | jdbc:mysql://localhost:3306/x_migration_test                          | must start with",
            "not JDBC          | postgresql://localhost:55432/x_migration_test                         | must start with",
            "prefix only       | jdbc:postgresql://                                                    | Refusing migration test target",
    })
    void unsafeUrlsAreRefusedWithoutConnecting(String label, String url, String reason) {
        assertThatThrownBy(() -> validateUrl(url)).as(label)
                .isInstanceOf(UnsafeTargetException.class)
                .hasMessageContaining(reason)
                .hasMessageNotContaining("secret")
                .hasMessageNotContaining(url);
    }

    @Test
    void blankUrlIsRefused() {
        assertThatThrownBy(() -> validateUrl("")).isInstanceOf(UnsafeTargetException.class);
        assertThatThrownBy(() -> validateUrl(null)).isInstanceOf(UnsafeTargetException.class);
        assertThatThrownBy(() -> validateUrl("jdbc:postgresql://localhost:55432/x migration_test"))
                .isInstanceOf(UnsafeTargetException.class);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "jdbc:postgresql://localhost:55432/codesentinel_migration_test | localhost | 55432 | codesentinel_migration_test",
            "jdbc:postgresql://127.0.0.1:55432/a_migration_test            | 127.0.0.1 | 55432 | a_migration_test",
            "jdbc:postgresql://[::1]:55432/b_migration_test                | [::1]     | 55432 | b_migration_test",
            "jdbc:postgresql://LocalHost:6000/C_migration_test             | localhost | 6000  | C_migration_test",
            "jdbc:postgresql://localhost/x_migration_test                  | localhost | 5432  | x_migration_test",
    })
    void loopbackUrlsAreAccepted(String url, String host, int port, String database) {
        assertThat(validateUrl(url)).isEqualTo(new TestDatabase(host, port, database));
    }

    @Test
    void userMustBeExplicitAndNonblank() {
        assertThatThrownBy(() -> requireUser(null)).isInstanceOf(UnsafeTargetException.class);
        assertThatThrownBy(() -> requireUser("  ")).isInstanceOf(UnsafeTargetException.class);
        assertThat(requireUser("v5test")).isEqualTo("v5test");
    }

    @Test
    void connectionPropertiesHoldOnlyUserAndOptionalPassword() {
        assertThat(connectionProperties("u", null)).containsOnlyKeys("user");
        assertThat(connectionProperties("u", "p")).containsOnlyKeys("user", "password");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"127.0.0.1", "::1", "127.0.0.9", "0:0:0:0:0:0:0:1", "::ffff:127.0.0.1"})
    void loopbackServerAddressesAreAccepted(String address) {
        verifyServer(new TestDatabase("localhost", 55432, "x_migration_test"), "x_migration_test", address, 55432);
    }

    @Test
    void connectedServerIdentityIsVerified() {
        TestDatabase expected = new TestDatabase("localhost", 55432, "x_migration_test");
        assertThatThrownBy(() -> verifyServer(expected, "codesentinel_db", "127.0.0.1", 55432))
                .hasMessageContaining("does not match");
        assertThatThrownBy(() -> verifyServer(expected, "y_migration_test", "127.0.0.1", 55432))
                .hasMessageContaining("does not match");
        assertThatThrownBy(() -> verifyServer(expected, null, "127.0.0.1", 55432))
                .hasMessageContaining("does not match");
        assertThatThrownBy(() -> verifyServer(expected, "x_migration_test", null, 55432))
                .hasMessageContaining("server address is unknown");
        for (String notAnIp : new String[]{"db.example.com", "bad.cafe", "localhost", "", "999.1.1.1.1"}) {
            assertThatThrownBy(() -> verifyServer(expected, "x_migration_test", notAnIp, 55432)).as(notAnIp)
                    .hasMessageContaining("server address is unknown");
        }
        assertThatThrownBy(() -> verifyServer(expected, "x_migration_test", "999.1.1.1", 55432))
                .hasMessageContaining("not a valid IP address");
        assertThatThrownBy(() -> verifyServer(expected, "x_migration_test", ":::zz", 55432))
                .hasMessageContaining("server address");
        for (String remote : new String[]{"10.0.0.5", "192.168.1.20", "2001:db8::1", "0.0.0.0", "::"}) {
            assertThatThrownBy(() -> verifyServer(expected, "x_migration_test", remote, 55432)).as(remote)
                    .hasMessageContaining("not a loopback address");
        }
        assertThatThrownBy(() -> verifyServer(expected, "x_migration_test", "127.0.0.1", 5432))
                .hasMessageContaining("port does not match");
        assertThatThrownBy(() -> verifyServer(expected, "x_migration_test", "127.0.0.1", null))
                .hasMessageContaining("port does not match");
    }

    // ================================================================== disposable database tests

    @Nested
    // Presence only: an absent property disables these tests, but ANY supplied value (empty, malformed,
    // remote) enables them so that validateUrl() refuses it loudly instead of the tests silently skipping.
    @EnabledIfSystemProperty(named = URL_PROPERTY, matches = "(?s).*")
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    class DisposableDatabase {

        /** SHA-256 of V1–V5 as approved; later migrations must never require changing them. */
        /*
         * Phase O0 follow-up: SHA-256 of each file's LF content as committed in git (`git show HEAD:<file>`), hashed after
         * CRLF -> LF ({@link MigrationFiles#lfBytes}). V1-V4 were first recorded from a Windows working copy where they were
         * CRLF, so CI's LF checkout failed although the content never changed (each file was committed once; identical
         * after line-ending normalisation). Any other change to a migration still fails this check.
         */
        private static final Map<String, String> IMMUTABLE = Map.of(
                "V1__init.sql", "d5b9ec6bd90ab9e7fa6cf2a15b9360bfb20e9d35e652feb8cb757cbd78891917",
                "V2__oauth_tokens_and_repos.sql", "a99e2d4fc4cb0dd9caf3084e77bf0a07192ca0eb23e74cc95d4781911af15395",
                "V3__indexing.sql", "1f9fc021376036702173691c565209e14b5d6bc007f4de6cec4ae822feeaa098",
                "V4__chunk_fulltext_search.sql", "3e178ae74d25d893a3cfcd85511cec5ece7e530816ed9d8e1ce7b572f9bf2970",
                "V5__agent_runs.sql", "3f565931479ef31eb479416edbd88f94360e973ebbb72d49cb63abcc12999531");

        private static final String CHECK = "23514";
        private static final String FOREIGN_KEY = "23503";
        private static final String UNIQUE = "23505";
        private static final String NOT_NULL = "23502";
        private static final String RESTRICT = "23001";

        private String url;
        private String user;
        private String password;
        private MigrateResult migration;
        private Connection c;
        private long alice;
        private long bob;
        private long aliceRepo;
        private long bobRepo;

        @BeforeAll
        void verifyTargetThenMigrate() throws Exception {
            url = System.getProperty(URL_PROPERTY);
            TestDatabase target = validateUrl(url);                  // 1. URL text, before any connection
            user = requireUser(System.getProperty(USER_PROPERTY));   // 2. explicit user
            password = System.getenv(PASSWORD_ENV);                  //    password only from the environment
            try (Connection probe = connect()) {
                try (Statement s = probe.createStatement(); ResultSet rs = s.executeQuery(
                        "SELECT current_database(), host(inet_server_addr()), inet_server_port()")) {
                    rs.next();
                    verifyServer(target, rs.getString(1), rs.getString(2), (Integer) rs.getObject(3));   // 3.
                }
                try (Statement s = probe.createStatement(); ResultSet rs = s.executeQuery(NON_EMPTY_PROBE)) {
                    rs.next();                                                                         // 4.
                    for (String kind : new String[]{"schemas", "relations", "functions", "types", "extensions"}) {
                        if (rs.getLong(kind) != 0) {
                            throw refuse("database '" + target.database() + "' is not empty (" + kind + ")");
                        }
                    }
                }
            }
            migration = Flyway.configure()
                    .dataSource(url, user, password)
                    .locations("classpath:db/migration")
                    .cleanDisabled(true)
                    .load()
                    .migrate();
        }

        private Connection connect() throws SQLException {
            return DriverManager.getConnection(url, connectionProperties(user, password));
        }

        @BeforeEach
        void openTransactionWithTwoUsersAndTheirRepos() throws SQLException {
            c = connect();
            c.setAutoCommit(false);
            alice = id("INSERT INTO users (github_id, login) VALUES (1001, 'alice') RETURNING id");
            bob = id("INSERT INTO users (github_id, login) VALUES (1002, 'bob') RETURNING id");
            aliceRepo = id("INSERT INTO repos (user_id, github_repo_id, full_name, default_branch, is_private)"
                    + " VALUES (" + alice + ", 501, 'alice/app', 'main', false) RETURNING id");
            bobRepo = id("INSERT INTO repos (user_id, github_repo_id, full_name, default_branch, is_private)"
                    + " VALUES (" + bob + ", 502, 'bob/app', 'main', false) RETURNING id");
        }

        @AfterEach
        void rollBack() throws SQLException {
            c.rollback();
            c.close();
        }

        // -------------------------------------------------------------- helpers

        private long id(String sql) throws SQLException {
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
                rs.next();
                return rs.getLong(1);
            }
        }

        private int exec(String sql) throws SQLException {
            try (Statement s = c.createStatement()) {
                return s.executeUpdate(sql);
            }
        }

        private List<String> strings(String sql) throws SQLException {
            List<String> out = new ArrayList<>();
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
            return out;
        }

        /** Runs {@code sql} inside a savepoint and expects PostgreSQL to refuse it with {@code sqlState}. */
        private void rejects(String sqlState, String sql) throws SQLException {
            Savepoint sp = c.setSavepoint();
            try {
                assertThatThrownBy(() -> exec(sql)).as(sql)
                        .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).as(sql).isEqualTo(sqlState));
            } finally {
                c.rollback(sp);
            }
        }

        private static String run(UUID id, long userId, long repoId, String goal, int pr, String status,
                                  int maxSteps, int stepsUsed, String totalTokens) {
            return "INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps, steps_used, total_tokens)"
                    + " VALUES ('" + id + "', " + userId + ", " + repoId + ", " + goal + ", " + pr + ", '" + status + "', "
                    + maxSteps + ", " + stepsUsed + ", " + totalTokens + ")";
        }

        private String validRun(UUID id) {
            return run(id, alice, aliceRepo, "'Review PR 7'", 7, "QUEUED", 8, 0, "NULL");
        }

        private UUID insertRun() throws SQLException {
            UUID id = UUID.randomUUID();
            exec(validRun(id));
            return id;
        }

        private static String step(UUID run, int stepNo, String status, String outputChars, String durationMs) {
            return "INSERT INTO agent_steps (run_id, step_no, tool, input, status, output_chars, started_at, duration_ms)"
                    + " VALUES ('" + run + "', " + stepNo + ", 'get_pr_files', '{\"pr\": 7}'::jsonb, '" + status + "', "
                    + outputChars + ", now(), " + durationMs + ")";
        }

        // -------------------------------------------------------------- migration

        @Test
        void v1ToV10AppliedToTheEmptyDatabase() throws SQLException {
            assertThat(migration.success).isTrue();
            assertThat(migration.migrationsExecuted)   // Phase O0: was 10 (V10 newest); V11-V13 came in Phases J and K
                    .isEqualTo(MigrationFiles.count());
            assertThat(migration.targetSchemaVersion).isEqualTo(MigrationFiles.latestVersion());
            assertThat(strings("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank"))
                    .containsExactlyElementsOf(MigrationFiles.versions().stream().map(String::valueOf).toList());   // Phase O0: was "1".."10"; V11-V13 came in Phases J and K
            assertThat(strings("SELECT tablename FROM pg_tables WHERE schemaname = 'public'"
                    + " AND tablename IN ('agent_runs', 'agent_steps') ORDER BY 1"))
                    .containsExactly("agent_runs", "agent_steps");
        }

        @Test
        void v1ToV5AreByteIdenticalToTheirRecordedHashes() throws Exception {
            for (Map.Entry<String, String> e : IMMUTABLE.entrySet()) {
                try (InputStream in = getClass().getResourceAsStream("/db/migration/" + e.getKey())) {
                    assertThat(in).as(e.getKey()).isNotNull();
                    String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                            .digest(MigrationFiles.lfBytes(in.readAllBytes())));
                    assertThat(sha).as(e.getKey()).isEqualTo(e.getValue());
                }
            }
            MigrationInfo[] applied = Flyway.configure().dataSource(url, user, password)
                    .locations("classpath:db/migration").load().info().applied();
            // Phase O0: was hasSize(10); every migration on the classpath, numbered 1..n without gaps, must be applied
            assertThat(MigrationFiles.versions())
                    .isEqualTo(java.util.stream.IntStream.rangeClosed(1, MigrationFiles.count()).boxed().toList());
            assertThat(applied).hasSize(MigrationFiles.count());
        }

        @Test
        void allExpectedConstraintsAndIndexesExist() throws SQLException {
            assertThat(strings("SELECT conname FROM pg_constraint WHERE conrelid IN"
                    + " ('agent_runs'::regclass, 'agent_steps'::regclass, 'repos'::regclass)"))
                    .contains("agent_runs_pkey", "fk_agent_runs_user", "fk_agent_runs_repo_owner",
                            "chk_agent_runs_status", "chk_agent_runs_max_steps", "chk_agent_runs_steps_used",
                            "chk_agent_runs_pr_number", "chk_agent_runs_total_tokens", "chk_agent_runs_goal_not_blank",
                            "agent_steps_pkey", "fk_agent_steps_run", "uq_agent_steps_run_step", "chk_agent_steps_status",
                            "chk_agent_steps_step_no", "chk_agent_steps_output_chars", "chk_agent_steps_duration_ms",
                            "uq_repos_id_user", "chk_agent_runs_worker_id_not_blank", "chk_agent_runs_running_has_lease");
            assertThat(strings("SELECT column_name FROM information_schema.columns WHERE table_name = 'agent_runs'"))
                    .contains("worker_id", "lease_expires_at");
            assertThat(strings("SELECT indexname FROM pg_indexes WHERE tablename = 'agent_runs'"))
                    .contains("idx_agent_runs_user_created", "idx_agent_runs_repo_created");
            // delete rules: r = RESTRICT, c = CASCADE
            assertThat(strings("SELECT conname || '=' || confdeltype::text FROM pg_constraint WHERE contype = 'f'"
                    + " AND conrelid IN ('agent_runs'::regclass, 'agent_steps'::regclass) ORDER BY 1"))
                    .containsExactly("fk_agent_runs_repo_owner=r", "fk_agent_runs_source_owner=r", "fk_agent_runs_user=r",
                            "fk_agent_steps_run=c");
            // no raw-output columns
            assertThat(strings("SELECT column_name FROM information_schema.columns WHERE table_name = 'agent_steps'"))
                    .doesNotContain("output", "response")
                    .containsExactlyInAnyOrder("id", "run_id", "step_no", "tool", "input", "status", "output_chars",
                            "error_code", "started_at", "duration_ms");
            assertThat(strings("SELECT col_description('agent_steps'::regclass, attnum) FROM pg_attribute"
                    + " WHERE attrelid = 'agent_steps'::regclass AND attname = 'input'"))
                    .singleElement().asString().contains("never contain GitHub tokens");
        }

        // -------------------------------------------------------------- agent_runs

        @Test
        void validRunIsAcceptedWithDefaultsAndNullOptionalFields() throws SQLException {
            UUID id = insertRun();
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(
                    "SELECT steps_used, total_tokens, model, result, error_code, started_at, finished_at, created_at"
                            + " FROM agent_runs WHERE id = '" + id + "'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt("steps_used")).isZero();
                for (String col : new String[]{"total_tokens", "model", "result", "error_code", "started_at", "finished_at"}) {
                    assertThat(rs.getObject(col)).as(col).isNull();
                }
                assertThat(rs.getTimestamp("created_at")).isNotNull();
            }
            // a finished run with every optional field set
            exec("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps, steps_used,"
                    + " total_tokens, model, result, error_code, started_at, finished_at) VALUES ('" + UUID.randomUUID()
                    + "', " + alice + ", " + aliceRepo + ", 'Check auth', 1, 'COMPLETED', 15, 15, 0, 'gpt-5.4-mini',"
                    + " '{\"findings\": []}'::jsonb, NULL, now(), now())");
        }

        @ParameterizedTest
        @ValueSource(strings = {"QUEUED", "RUNNING", "COMPLETED", "INCOMPLETE", "STEP_LIMIT_REACHED", "BUDGET_EXCEEDED",
                "FAILED", "WAITING_APPROVAL", "EXECUTING", "CANCELLED"})
        void everyAllowedRunStatusIsAccepted(String status) throws SQLException {
            UUID id = UUID.randomUUID();
            if (status.equals("CANCELLED")) {
                // Phase O0: V7 made CANCELLED action-only; V13 (Phase K) lets a user cancel a REVIEW run as well
                // (chk_agent_runs_action_states, V13 line 9), so a review run may now be CANCELLED ...
                exec(run(id, alice, aliceRepo, "'g'", 1, status, 1, 0, "NULL"));
                // ... and an ACTION run still may be, too
                UUID source = UUID.randomUUID();
                exec(run(source, alice, aliceRepo, "'g'", 1, "COMPLETED", 1, 0, "NULL"));
                exec("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps, run_kind,"
                        + " source_run_id) VALUES ('" + UUID.randomUUID() + "', " + alice + ", " + aliceRepo
                        + ", 'g', 1, 'CANCELLED', 1, 'ACTION', '" + source + "')");
            } else if (Set.of("WAITING_APPROVAL", "EXECUTING").contains(status)) {
                // V7 (unchanged by V13): these states are allowed only on ACTION runs, which need a COMPLETED review
                // run as source
                rejects(CHECK, run(id, alice, aliceRepo, "'g'", 1, status, 1, 0, "NULL"));
                UUID source = UUID.randomUUID();
                exec(run(source, alice, aliceRepo, "'g'", 1, "COMPLETED", 1, 0, "NULL"));
                exec("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps, run_kind,"
                        + " source_run_id) VALUES ('" + id + "', " + alice + ", " + aliceRepo + ", 'g', 1, '" + status
                        + "', 1, 'ACTION', '" + source + "')");
            } else if (status.equals("RUNNING")) {
                // V6: a RUNNING run must have an owner and a lease
                rejects(CHECK, run(id, alice, aliceRepo, "'g'", 1, status, 1, 0, "NULL"));
                exec("INSERT INTO agent_runs (id, user_id, repo_id, goal, pr_number, status, max_steps, worker_id,"
                        + " lease_expires_at) VALUES ('" + id + "', " + alice + ", " + aliceRepo
                        + ", 'g', 1, 'RUNNING', 1, 'worker-1', now() + interval '1 minute')");
            } else {
                exec(run(id, alice, aliceRepo, "'g'", 1, status, 1, 0, "NULL"));
            }
        }

        @Test
        void invalidRunValuesAreRejected() throws SQLException {
            rejects(CHECK, run(UUID.randomUUID(), alice, aliceRepo, "'g'", 1, "DONE", 8, 0, "NULL"));
            rejects(CHECK, run(UUID.randomUUID(), alice, aliceRepo, "'g'", 1, "queued", 8, 0, "NULL"));
            rejects(CHECK, run(UUID.randomUUID(), alice, aliceRepo, "'g'", 1, "QUEUED", 16, 0, "NULL"));
            rejects(CHECK, run(UUID.randomUUID(), alice, aliceRepo, "'g'", 1, "QUEUED", 50, 0, "NULL"));
            rejects(CHECK, run(UUID.randomUUID(), alice, aliceRepo, "'g'", 1, "QUEUED", 0, 0, "NULL"));
            rejects(CHECK, run(UUID.randomUUID(), alice, aliceRepo, "'g'", 1, "QUEUED", -1, 0, "NULL"));
            rejects(CHECK, run(UUID.randomUUID(), alice, aliceRepo, "'g'", 1, "QUEUED", 8, 9, "NULL"));
            rejects(CHECK, run(UUID.randomUUID(), alice, aliceRepo, "'g'", 1, "QUEUED", 8, -1, "NULL"));
            rejects(CHECK, run(UUID.randomUUID(), alice, aliceRepo, "'g'", 0, "QUEUED", 8, 0, "NULL"));
            rejects(CHECK, run(UUID.randomUUID(), alice, aliceRepo, "'g'", -7, "QUEUED", 8, 0, "NULL"));
            rejects(CHECK, run(UUID.randomUUID(), alice, aliceRepo, "'g'", 1, "QUEUED", 8, 0, "-1"));
            rejects(CHECK, run(UUID.randomUUID(), alice, aliceRepo, "''", 1, "QUEUED", 8, 0, "NULL"));
            rejects(CHECK, run(UUID.randomUUID(), alice, aliceRepo, "'   '", 1, "QUEUED", 8, 0, "NULL"));
            rejects(CHECK, run(UUID.randomUUID(), alice, aliceRepo, "E' \\t\\n\\r '", 1, "QUEUED", 8, 0, "NULL"));
            rejects(NOT_NULL, run(UUID.randomUUID(), alice, aliceRepo, "NULL", 1, "QUEUED", 8, 0, "NULL"));
        }

        @Test
        void stepsUsedMayRiseToMaxStepsButNotBeyond() throws SQLException {
            UUID id = insertRun();
            assertThat(exec("UPDATE agent_runs SET steps_used = 8 WHERE id = '" + id + "'")).isEqualTo(1);
            rejects(CHECK, "UPDATE agent_runs SET steps_used = 9 WHERE id = '" + id + "'");
            rejects(CHECK, "UPDATE agent_runs SET max_steps = 7 WHERE id = '" + id + "'");
        }

        // -------------------------------------------------------------- ownership

        @Test
        void userCanCreateARunForTheirOwnRepository() throws SQLException {
            exec(run(UUID.randomUUID(), alice, aliceRepo, "'mine'", 1, "QUEUED", 8, 0, "NULL"));
            exec(run(UUID.randomUUID(), bob, bobRepo, "'mine'", 1, "QUEUED", 8, 0, "NULL"));
        }

        @Test
        void userCannotCreateARunForAnotherUsersRepository() throws SQLException {
            rejects(FOREIGN_KEY, run(UUID.randomUUID(), alice, bobRepo, "'not mine'", 1, "QUEUED", 8, 0, "NULL"));
            rejects(FOREIGN_KEY, run(UUID.randomUUID(), bob, aliceRepo, "'not mine'", 1, "QUEUED", 8, 0, "NULL"));
        }

        @Test
        void invalidOwnershipRelationshipsAreRejected() throws SQLException {
            rejects(FOREIGN_KEY, run(UUID.randomUUID(), alice, 999_999_999L, "'g'", 1, "QUEUED", 8, 0, "NULL"));
            rejects(FOREIGN_KEY, run(UUID.randomUUID(), 999_999_999L, aliceRepo, "'g'", 1, "QUEUED", 8, 0, "NULL"));
            UUID id = insertRun();
            // a run cannot be moved to another user's repository afterwards
            rejects(FOREIGN_KEY, "UPDATE agent_runs SET repo_id = " + bobRepo + " WHERE id = '" + id + "'");
            rejects(FOREIGN_KEY, "UPDATE agent_runs SET user_id = " + bob + " WHERE id = '" + id + "'");
            // nor can the repository change owner underneath its runs
            rejects(RESTRICT, "UPDATE repos SET user_id = " + bob + " WHERE id = " + aliceRepo);
        }

        // -------------------------------------------------------------- agent_steps

        @Test
        void startedStepWithNullMetricsIsAccepted() throws SQLException {
            UUID run = insertRun();
            exec(step(run, 1, "STARTED", "NULL", "NULL"));
            assertThat(strings("SELECT coalesce(output_chars::text, 'null') || '/' || coalesce(duration_ms::text, 'null')"
                    + " FROM agent_steps WHERE run_id = '" + run + "'")).containsExactly("null/null");
        }

        @ParameterizedTest
        @ValueSource(strings = {"OK", "ERROR", "REJECTED", "INTERRUPTED"})
        void startedStepIsCompletedInPlace(String terminal) throws SQLException {
            UUID run = insertRun();
            long stepId = id(step(run, 1, "STARTED", "NULL", "NULL") + " RETURNING id");
            assertThat(exec("UPDATE agent_steps SET status = '" + terminal + "', output_chars = 1234, duration_ms = 56,"
                    + " error_code = " + (terminal.equals("OK") ? "NULL" : "'E_" + terminal + "'")
                    + " WHERE id = " + stepId)).isEqualTo(1);
            assertThat(strings("SELECT id || ':' || status FROM agent_steps WHERE run_id = '" + run + "'"))
                    .containsExactly(stepId + ":" + terminal);   // same row, no second row
        }

        @Test
        void invalidStepValuesAreRejected() throws SQLException {
            UUID run = insertRun();
            rejects(CHECK, step(run, 1, "DONE", "NULL", "NULL"));
            rejects(CHECK, step(run, 1, "ok", "NULL", "NULL"));
            rejects(CHECK, step(run, 0, "STARTED", "NULL", "NULL"));
            rejects(CHECK, step(run, -1, "STARTED", "NULL", "NULL"));
            rejects(CHECK, step(run, 1, "OK", "-1", "10"));
            rejects(CHECK, step(run, 1, "OK", "10", "-1"));
            rejects(FOREIGN_KEY, step(UUID.randomUUID(), 1, "STARTED", "NULL", "NULL"));
            rejects(NOT_NULL, "INSERT INTO agent_steps (run_id, step_no, tool, status, started_at)"
                    + " VALUES ('" + run + "', 1, 'get_pr_files', 'STARTED', now())");
        }

        @Test
        void duplicateStepNumberInTheSameRunIsRejected() throws SQLException {
            UUID run = insertRun();
            UUID other = insertRun();
            exec(step(run, 1, "STARTED", "NULL", "NULL"));
            rejects(UNIQUE, step(run, 1, "OK", "1", "1"));
            exec(step(run, 2, "STARTED", "NULL", "NULL"));
            exec(step(other, 1, "STARTED", "NULL", "NULL"));   // same number in a different run is fine
        }

        // -------------------------------------------------------------- deletion policy

        @Test
        void deletingARunCascadesToItsSteps() throws SQLException {
            UUID run = insertRun();
            UUID kept = insertRun();
            exec(step(run, 1, "OK", "1", "1"));
            exec(step(run, 2, "OK", "1", "1"));
            exec(step(kept, 1, "OK", "1", "1"));
            assertThat(exec("DELETE FROM agent_runs WHERE id = '" + run + "'")).isEqualTo(1);
            assertThat(strings("SELECT count(*) FROM agent_steps WHERE run_id = '" + run + "'")).containsExactly("0");
            assertThat(strings("SELECT count(*) FROM agent_steps WHERE run_id = '" + kept + "'")).containsExactly("1");
        }

        @Test
        void repositoryAndUserWithAgentHistoryCannotBeDeleted() throws SQLException {
            insertRun();
            rejects(RESTRICT, "DELETE FROM repos WHERE id = " + aliceRepo);
            // users -> repos is ON DELETE CASCADE (V2), but the cascade stops at the agent history
            rejects(RESTRICT, "DELETE FROM users WHERE id = " + alice);
            // without agent history the existing V2/V3 cascades are unchanged
            assertThat(exec("DELETE FROM repos WHERE id = " + bobRepo)).isEqualTo(1);
            assertThat(exec("DELETE FROM users WHERE id = " + bob)).isEqualTo(1);
        }
    }
}
