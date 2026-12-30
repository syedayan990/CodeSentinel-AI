package io.github.syedayan990.codesentinel.e2e;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Phase 1E-B1: the refusal rules for the browser E2E harness. Pure functions (no I/O except the explicit port probe
 * and directory checks), so {@code E2eSafetyGuardsTest} can prove every rule without any database or Redis.
 *
 * <p>The harness may only ever talk to the resources the orchestrator created for this one run:
 * a fresh PostgreSQL cluster on 127.0.0.1:15432 and a fresh Redis container on 127.0.0.1:16379. Everything else
 * (the development PostgreSQL on 5432, the application Redis on 6380, a default Redis on 6379, earlier phase
 * clusters on 55432 / 56379) is refused by name, not merely avoided.
 */
public final class E2eSafetyGuards {

    /** Fixed E2E ports (all below the Windows dynamic range 49152+). */
    public static final int DB_PORT = 15432;
    public static final int REDIS_PORT = 16379;
    public static final int APP_PORT = 18080;
    public static final int MANAGEMENT_PORT = 18081;
    public static final int VITE_PORT = 15173;

    /** Ports that belong to development services or to earlier test phases: never used by E2E. */
    static final Set<Integer> REFUSED_DB_PORTS = Set.of(5432, 55432, 55433);
    static final Set<Integer> REFUSED_REDIS_PORTS = Set.of(6379, 6380, 56379);

    static final String PROTECTED_DATABASE = "codesentinel_db";
    static final Pattern RUN_ID = Pattern.compile("^[0-9]{8}-[0-9]{6}-[a-f0-9]{6}$");
    static final Pattern E2E_DATABASE = Pattern.compile("^e2e_[0-9]{8}_[0-9]{6}_[a-f0-9]{6}_migration_test$");
    static final Pattern RUN_DIR_NAME = Pattern.compile("^cs-e2e-[0-9]{8}-[0-9]{6}-[a-f0-9]{6}$");
    static final Pattern REDIS_CONTAINER = Pattern.compile("^cs-e2e-[0-9]{8}-[0-9]{6}-[a-f0-9]{6}$");
    private static final Set<String> LOOPBACK_HOSTS = Set.of("127.0.0.1", "localhost", "[::1]", "::1");

    private E2eSafetyGuards() {
    }

    public static final class Refused extends IllegalStateException {
        Refused(String message) {
            super("E2E safety guard refused: " + message);
        }
    }

    static Refused refuse(String message) {
        return new Refused(message);
    }

    // ------------------------------------------------------------------ run identity

    public static String requireRunId(String runId) {
        if (runId == null || !RUN_ID.matcher(runId).matches()) {
            throw refuse("run id must look like 20261226-210000-ab12cd");
        }
        return runId;
    }

    /** The database name is derived from the run id, so it can never be an existing or development database. */
    public static String databaseNameFor(String runId) {
        return "e2e_" + requireRunId(runId).replace('-', '_') + "_migration_test";
    }

    public static String containerNameFor(String runId) {
        return "cs-e2e-" + requireRunId(runId);
    }

    /**
     * The run directory must be {@code <system temp>/cs-e2e-<runId>}, already created by the orchestrator for this
     * run, and must not yet contain a hand-off file (a leftover would mean a crashed or concurrent run).
     */
    public static Path requireRunDirectory(Path tempRoot, String runId, Path runDir) {
        Objects.requireNonNull(tempRoot, "tempRoot");
        Objects.requireNonNull(runDir, "runDir");
        Path expected = tempRoot.toAbsolutePath().normalize().resolve("cs-e2e-" + requireRunId(runId));
        Path actual = runDir.toAbsolutePath().normalize();
        if (!actual.equals(expected)) {
            throw refuse("run directory must be " + expected + " for this run id");
        }
        if (!RUN_DIR_NAME.matcher(actual.getFileName().toString()).matches()) {
            throw refuse("run directory name is not a cs-e2e run directory");
        }
        if (!Files.isDirectory(actual)) {
            throw refuse("run directory does not exist (the orchestrator creates it)");
        }
        if (Files.exists(actual.resolve(E2eHandoff.HANDOFF_FILE)) || Files.exists(actual.resolve(E2eHandoff.SHORT_TOKEN_FILE))) {
            throw refuse("run directory already holds a hand-off file; run the crash-recovery cleanup first");
        }
        return actual;
    }

    // ------------------------------------------------------------------ PostgreSQL

    public record DatabaseTarget(String host, int port, String database) {
    }

    /**
     * Accepts exactly {@code jdbc:postgresql://127.0.0.1:15432/e2e_<run>_migration_test}: loopback host, explicit
     * E2E port, the run's own database name, no credentials, options or escapes.
     */
    public static DatabaseTarget validateDatabaseUrl(String url, String runId) {
        if (url == null || url.isBlank()) {
            throw refuse("no datasource URL given (an explicit override is required)");
        }
        String prefix = "jdbc:postgresql://";
        if (!url.startsWith(prefix)) {
            throw refuse("datasource URL must start with " + prefix);
        }
        String rest = url.substring(prefix.length());
        if (rest.contains("@") || rest.contains("?") || rest.contains(";") || rest.contains("#") || rest.contains("%")
                || rest.contains(",") || rest.chars().anyMatch(Character::isWhitespace)) {
            throw refuse("datasource URL must not carry credentials, options, several hosts or escapes");
        }
        int slash = rest.indexOf('/');
        if (slash < 1) {
            throw refuse("datasource URL must name a host, port and database");
        }
        String hostPort = rest.substring(0, slash);
        String database = rest.substring(slash + 1);
        int colon = hostPort.lastIndexOf(':');
        if (colon < 1) {
            throw refuse("datasource URL must give the port explicitly");
        }
        String host = hostPort.substring(0, colon).toLowerCase(Locale.ROOT);
        int port = parsePort(hostPort.substring(colon + 1));
        if (!host.equals("127.0.0.1")) {
            throw refuse("datasource host must be 127.0.0.1");
        }
        if (REFUSED_DB_PORTS.contains(port)) {
            throw refuse("PostgreSQL port " + port + " belongs to the development database or an earlier test phase");
        }
        if (port != DB_PORT) {
            throw refuse("PostgreSQL port must be the E2E port " + DB_PORT);
        }
        if (database.equalsIgnoreCase(PROTECTED_DATABASE)) {
            throw refuse("the development database " + PROTECTED_DATABASE + " is never used");
        }
        if (!database.equals(databaseNameFor(runId)) || !E2E_DATABASE.matcher(database).matches()) {
            throw refuse("database must be this run's " + databaseNameFor(runId));
        }
        return new DatabaseTarget(host, port, database);
    }

    /** What the server itself reports must match the target, and the cluster must live in this run's directory. */
    public static void verifyDatabaseServer(DatabaseTarget target, String currentDatabase, String serverAddress,
                                            Integer serverPort, String dataDirectory, Path runDir) {
        if (!target.database().equals(currentDatabase)) {
            throw refuse("server reports database " + currentDatabase + ", expected " + target.database());
        }
        if (serverAddress == null || !(serverAddress.equals("127.0.0.1") || serverAddress.equals("::1"))) {
            throw refuse("server is not reached over loopback");
        }
        if (serverPort == null || serverPort != target.port()) {
            throw refuse("server reports port " + serverPort + ", expected " + target.port());
        }
        if (dataDirectory == null || runDir == null) {
            throw refuse("cluster data directory unknown");
        }
        Path data = Path.of(dataDirectory).toAbsolutePath().normalize();
        Path expected = runDir.toAbsolutePath().normalize().resolve("pg").resolve("data");
        if (!data.toString().equalsIgnoreCase(expected.toString())) {
            throw refuse("cluster data directory is not this run's cluster");
        }
    }

    public static void requireEmptyDatabase(long publicRelations) {
        if (publicRelations != 0) {
            throw refuse("database is not empty (" + publicRelations + " relations in public)");
        }
    }

    // ------------------------------------------------------------------ Redis

    public record RedisTarget(String host, int port) {
    }

    public static RedisTarget validateRedisTarget(String host, int port, String appRedisPortEnv) {
        String h = host == null ? "" : host.strip().toLowerCase(Locale.ROOT);
        if (!h.equals("127.0.0.1")) {
            throw refuse("Redis host must be 127.0.0.1");
        }
        if (REFUSED_REDIS_PORTS.contains(port)) {
            throw refuse("Redis port " + port + " belongs to the application Redis, a default Redis or an earlier phase");
        }
        if (appRedisPortEnv != null && appRedisPortEnv.strip().equals(String.valueOf(port))) {
            throw refuse("Redis port " + port + " is the application's REDIS_PORT");
        }
        if (port != REDIS_PORT) {
            throw refuse("Redis port must be the E2E port " + REDIS_PORT);
        }
        return new RedisTarget(h, port);
    }

    /** PING must answer PONG, DBSIZE 0, and INFO run_id must equal the id the orchestrator read from its container. */
    public static void verifyRedisReplies(String ping, String dbsize, String runIdReported, String runIdExpected) {
        if (!"+PONG".equals(ping)) {
            throw refuse("Redis did not answer PONG without a password");
        }
        if (!":0".equals(dbsize)) {
            throw refuse("Redis is not empty");
        }
        if (runIdExpected == null || !runIdExpected.matches("^[0-9a-f]{40}$")) {
            throw refuse("the orchestrator did not record the container's Redis run_id");
        }
        if (!runIdExpected.equals(runIdReported)) {
            throw refuse("Redis on the E2E port is not the container this run created");
        }
    }

    /** The effective Spring Redis settings must point exactly at the verified instance and nowhere else. */
    public static void requireRedisProperties(Map<String, String> effective, RedisTarget target) {
        if (!target.host().equals(effective.get("spring.data.redis.host"))
                || !String.valueOf(target.port()).equals(effective.get("spring.data.redis.port"))) {
            throw refuse("spring.data.redis host/port do not point at the verified E2E Redis");
        }
        String url = effective.get("spring.data.redis.url");
        if (url != null && !url.isBlank()) {
            throw refuse("spring.data.redis.url must not be set");
        }
        for (String key : new String[]{"spring.data.redis.sentinel.nodes", "spring.data.redis.cluster.nodes"}) {
            String v = effective.get(key);
            if (v != null && !v.isBlank()) {
                throw refuse(key + " must not be set");
            }
        }
    }

    public static void requireDatasourceProperties(Map<String, String> effective, String expectedUrl) {
        if (!expectedUrl.equals(effective.get("spring.datasource.url"))) {
            throw refuse("spring.datasource.url is not the explicit E2E override");
        }
        if (!"true".equals(effective.get("spring.flyway.clean-disabled"))) {
            throw refuse("spring.flyway.clean-disabled must be true");
        }
        String flywayUrl = effective.get("spring.flyway.url");
        if (flywayUrl != null && !flywayUrl.isBlank()) {
            throw refuse("spring.flyway.url must not redirect migrations elsewhere");
        }
    }

    // ------------------------------------------------------------------ outbound URLs

    /** Accepts only http(s) URLs whose host is loopback; no user info. */
    public static void requireLoopbackUrl(String name, String value) {
        if (value == null || value.isBlank()) {
            throw refuse(name + " is not set; every provider URL must be explicitly pointed at a local fake");
        }
        URI uri;
        try {
            uri = URI.create(value.strip());
        } catch (IllegalArgumentException e) {
            throw refuse(name + " is not a valid URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw refuse(name + " must be http(s)");
        }
        if (uri.getRawUserInfo() != null) {
            throw refuse(name + " must not carry user info");
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!LOOPBACK_HOSTS.contains(host)) {
            throw refuse(name + " points at a non-loopback host");
        }
    }

    /**
     * Every effective property that names an outbound endpoint for OpenAI, GitHub, OAuth or the scope upgrade must be
     * loopback. {@code required} must be present; any other matching key that is set must be loopback too.
     */
    public static void requireLoopbackProviders(Map<String, String> effective, Set<String> required) {
        for (String key : required) {
            requireLoopbackUrl(key, effective.get(key));
        }
        for (Map.Entry<String, String> e : effective.entrySet()) {
            String key = e.getKey().toLowerCase(Locale.ROOT);
            boolean provider = key.startsWith("spring.ai.") || key.startsWith("app.github.")
                    || key.startsWith("spring.security.oauth2.") || key.startsWith("app.actions.");
            boolean endpoint = key.endsWith("url") || key.endsWith("uri") || key.endsWith("base-url")
                    || key.endsWith("endpoint") || key.endsWith("api-url");
            if (provider && endpoint && e.getValue() != null && !e.getValue().isBlank()
                    && !isInboundMcpServerPath(key, e.getValue())) {
                requireLoopbackUrl(e.getKey(), e.getValue());
            }
        }
    }

    /**
     * The MCP SERVER's own endpoint (e.g. {@code spring.ai.mcp.server.streamable-http.mcp-endpoint: /mcp}) is the
     * application's inbound route, not an outbound destination. Only a plain absolute path is exempt: anything with a
     * scheme, authority ({@code //host}) or other shape is still checked, and MCP CLIENT keys are never exempt.
     */
    static boolean isInboundMcpServerPath(String lowerKey, String value) {
        String v = value.strip();
        return lowerKey.startsWith("spring.ai.mcp.server.") && v.matches("^/[A-Za-z0-9._~/-]*$") && !v.startsWith("//");
    }

    /** Fails closed when real provider credentials or endpoints are present in the environment. */
    public static void requireCleanEnvironment(Map<String, String> env) {
        for (String key : env.keySet()) {
            String k = key.toUpperCase(Locale.ROOT);
            if (k.startsWith("OPENAI_") || k.startsWith("SPRING_AI_") || k.startsWith("GITHUB_") || k.equals("GH_TOKEN")
                    || k.equals("DB_URL") || k.equals("DB_USERNAME") || k.equals("DB_PASSWORD") || k.equals("REDIS_PASSWORD")
                    || k.startsWith("SPRING_DATASOURCE_") || k.startsWith("SPRING_DATA_REDIS_") || k.equals("JWT_SECRET")
                    || k.equals("TOKEN_ENCRYPTION_KEY") || k.equals("TOKEN_ENC_KEY") || k.startsWith("APP_GITHUB_") || k.startsWith("APP_JWT_")) {
                throw refuse("environment variable " + key + " must be removed before starting the harness");
            }
        }
    }

    // ------------------------------------------------------------------ ports

    /** True when nothing listens on 127.0.0.1:port (probe by binding; never connects to anything). */
    public static boolean isFree(int port) {
        try (ServerSocket probe = new ServerSocket()) {
            probe.setReuseAddress(false);
            probe.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public static void requireFreePorts(int... ports) {
        for (int port : ports) {
            if (!isFree(port)) {
                throw refuse("port " + port + " is in use; nothing is stopped to free it");
            }
        }
    }

    private static int parsePort(String text) {
        if (!text.matches("^[0-9]{1,5}$")) {
            throw refuse("port is not a number");
        }
        int port = Integer.parseInt(text);
        if (port < 1 || port > 65535) {
            throw refuse("port out of range");
        }
        return port;
    }
}
