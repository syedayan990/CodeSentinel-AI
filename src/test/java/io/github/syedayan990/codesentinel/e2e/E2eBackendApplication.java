package io.github.syedayan990.codesentinel.e2e;

import io.github.syedayan990.codesentinel.CodeSentinelAiApplication;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * Test-only launcher for the browser E2E run: the REAL application (all controllers, services, repositories,
 * security filters, the Redis-backed IndexingQueue and IndexingWorker, the outbox) plus the test-only
 * {@link E2eHarnessConfiguration}. Started by the orchestrator with
 * {@code mvnw -o spring-boot:test-run -Dspring-boot.run.main-class=io.github.syedayan990.codesentinel.e2e.E2eBackendApplication},
 * so it exists only on the test classpath and never in the production jar. Nothing is mocked.
 *
 * <p>Order, each step refusing on any doubt:
 * <ol>
 *   <li>FIRST, before anything else runs: the egress guard installed (connections AND host-name resolution; fails
 *       closed if any JDK or Netty target cannot be instrumented) and armed with only the E2E PostgreSQL and Redis ports</li>
 *   <li>environment: run id and run directory from the orchestrator; no real provider credentials present</li>
 *   <li>local fakes started on loopback, their ports added to the allow-list, then the self-test of every transport
 *       and every resolution path</li>
 *   <li>PostgreSQL pre-check over JDBC: this run's database, loopback, port 15432, this run's cluster, EMPTY</li>
 *   <li>Redis pre-check over a raw socket: 127.0.0.1:16379, PONG, DBSIZE 0, run_id of this run's container</li>
 *   <li>per-run random JWT secret and token key, held only in an in-memory, highest-precedence property source</li>
 *   <li>before any bean exists, the EFFECTIVE configuration is checked: datasource, Flyway clean disabled, Redis, and
 *       every OpenAI / GitHub / OAuth / scope-upgrade URL loopback</li>
 * </ol>
 * Stop: the orchestrator creates {@code stop.request} in the run directory; the app closes and deletes the hand-off files.
 */
public final class E2eBackendApplication {

    static final String ENV_RUN_ID = "CODESENTINEL_E2E_RUN_ID";
    static final String ENV_RUN_DIR = "CODESENTINEL_E2E_RUN_DIR";
    static final String ENV_DB_PASSWORD = "CODESENTINEL_E2E_DB_PASSWORD";
    static final String DB_USER = "cs_e2e";
    static final String STOP_FILE = "stop.request";
    static final String REDIS_RUN_ID_FILE = "redis-run-id.txt";

    /** Provider endpoints that must be set and loopback before the context starts. */
    static final Set<String> REQUIRED_LOOPBACK = Set.of(
            "spring.ai.openai.base-url", "spring.ai.openai.chat.base-url", "spring.ai.openai.embedding.base-url",
            "app.github.api-url", "app.actions.scope-upgrade-url",
            "spring.security.oauth2.client.provider.github.authorization-uri",
            "spring.security.oauth2.client.provider.github.token-uri",
            "spring.security.oauth2.client.provider.github.user-info-uri");

    private E2eBackendApplication() {
    }

    public static void main(String[] args) throws Exception {
        // 0. FIRST: the egress guard (connections and name resolution), armed before any other code in this JVM can
        //    open a socket or resolve a name. It starts with only the E2E PostgreSQL and Redis ports allowed; the fakes'
        //    ports are added once they are bound. Fails closed if any required instrumentation is missing.
        E2eEgressPolicy policy = new E2eEgressPolicy().allowPort(E2eSafetyGuards.DB_PORT).allowPort(E2eSafetyGuards.REDIS_PORT);
        E2eEgressGuard.install();
        E2eEgressGuard.arm(policy);

        Map<String, String> env = System.getenv();
        String runId = E2eSafetyGuards.requireRunId(env.get(ENV_RUN_ID));
        Path runDir = E2eSafetyGuards.requireRunDirectory(Path.of(System.getProperty("java.io.tmpdir")), runId,
                Path.of(requireEnv(env, ENV_RUN_DIR)));
        Map<String, String> others = new HashMap<>(env);
        others.keySet().removeIf(k -> k.startsWith("CODESENTINEL_E2E_"));
        E2eSafetyGuards.requireCleanEnvironment(others);
        String dbPassword = requireEnv(env, ENV_DB_PASSWORD);
        E2eSafetyGuards.requireFreePorts(E2eSafetyGuards.APP_PORT, E2eSafetyGuards.MANAGEMENT_PORT);

        // 2. fakes on loopback (no name resolution involved), then their ports join the allow-list, then the self-test
        E2eFakeGitHub gitHub = new E2eFakeGitHub();
        E2eFakeOpenAi openAi = new E2eFakeOpenAi();
        policy.allowPort(gitHub.port()).allowPort(openAi.port());
        Map<String, String> selfTest = E2eEgressGuard.selfTest();
        E2eEgressGuard.requireSelfTestPassed(selfTest);

        // 3. PostgreSQL
        String dbUrl = "jdbc:postgresql://127.0.0.1:" + E2eSafetyGuards.DB_PORT + "/" + E2eSafetyGuards.databaseNameFor(runId);
        E2eSafetyGuards.DatabaseTarget database = E2eSafetyGuards.validateDatabaseUrl(dbUrl, runId);
        precheckDatabase(database, dbUrl, dbPassword, runDir);

        // 4. Redis
        E2eSafetyGuards.RedisTarget redis = E2eSafetyGuards.validateRedisTarget("127.0.0.1", E2eSafetyGuards.REDIS_PORT, env.get("REDIS_PORT"));
        String redisRunId = Files.readString(runDir.resolve(REDIS_RUN_ID_FILE), StandardCharsets.UTF_8).strip();
        precheckRedis(redis, redisRunId);

        // 5. configuration (in memory only)
        Map<String, Object> props = harnessProperties(dbUrl, dbPassword, gitHub, openAi);
        E2eRuntime runtime = new E2eRuntime(runId, runDir, database, redisRunId, gitHub, openAi, selfTest, random(32));

        SpringApplication app = new SpringApplication(CodeSentinelAiApplication.class, E2eHarnessConfiguration.class);
        app.addInitializers(ctx -> {
            ConfigurableEnvironment environment = ctx.getEnvironment();
            environment.getPropertySources().addFirst(new MapPropertySource("e2eHarness", props));
            verifyEffectiveConfiguration(environment, dbUrl, redis);
            ctx.getBeanFactory().registerSingleton("e2eRuntime", runtime);
            ctx.getBeanFactory().registerSingleton("e2eTestClassesExcludeFilter", new E2eHarnessConfiguration.TestClassesExcludeFilter());
        });
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            E2eHandoff.deleteAll(runDir);
            runtime.closeAll();
        }, "e2e-cleanup"));
        ConfigurableApplicationContext ctx = app.run(args);
        watchForStop(ctx, runDir);
    }

    static Map<String, Object> harnessProperties(String dbUrl, String dbPassword, E2eFakeGitHub gitHub, E2eFakeOpenAi openAi) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("server.address", "127.0.0.1");
        p.put("server.port", E2eSafetyGuards.APP_PORT);
        p.put("management.server.address", "127.0.0.1");
        p.put("management.server.port", E2eSafetyGuards.MANAGEMENT_PORT);
        p.put("spring.datasource.url", dbUrl);
        p.put("spring.datasource.username", DB_USER);
        p.put("spring.datasource.password", dbPassword);
        p.put("spring.flyway.clean-disabled", "true");
        p.put("spring.data.redis.host", "127.0.0.1");
        p.put("spring.data.redis.port", String.valueOf(E2eSafetyGuards.REDIS_PORT));
        p.put("spring.data.redis.password", "");
        p.put("spring.data.redis.database", "0");
        p.put("app.jwt.secret", random(48));                 // fresh per run, never written anywhere
        p.put("app.jwt.expiry", "30m");
        p.put("app.crypto.token-key", random(32));
        p.put("spring.ai.openai.api-key", "e2e-not-a-real-key");
        p.put("spring.ai.openai.base-url", openAi.baseUrl());
        p.put("spring.ai.openai.chat.base-url", openAi.baseUrl());
        p.put("spring.ai.openai.embedding.base-url", openAi.baseUrl());
        p.put("app.github.api-url", gitHub.baseUrl());
        p.put("spring.security.oauth2.client.registration.github.client-id", "e2e-client-id");
        p.put("spring.security.oauth2.client.registration.github.client-secret", "e2e-client-secret");
        // pinned to the app's own loopback callback (the default "{baseUrl}/..." template is not checkable as a URL)
        p.put("spring.security.oauth2.client.registration.github.redirect-uri",
                "http://127.0.0.1:" + E2eSafetyGuards.APP_PORT + "/login/oauth2/code/github");
        p.put("spring.security.oauth2.client.provider.github.authorization-uri", gitHub.baseUrl() + "/login/oauth/authorize");
        p.put("spring.security.oauth2.client.provider.github.token-uri", gitHub.baseUrl() + "/login/oauth/access_token");
        p.put("spring.security.oauth2.client.provider.github.user-info-uri", gitHub.baseUrl() + "/user");
        p.put("app.actions.scope-upgrade-url", "http://127.0.0.1:" + E2eSafetyGuards.APP_PORT + "/oauth2/authorization/github");
        p.put("app.budget.enabled", "true");                 // the daily budget stays enforced
        p.put("app.indexing.debug-delay-ms", "150");          // existing setting: makes indexing progress observable
        return p;
    }

    /** Checks the configuration the context will actually bind, before any bean is created. */
    static void verifyEffectiveConfiguration(ConfigurableEnvironment environment, String dbUrl, E2eSafetyGuards.RedisTarget redis) {
        Map<String, String> effective = new HashMap<>();
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (source instanceof EnumerablePropertySource<?> e) {
                for (String name : e.getPropertyNames()) {
                    String n = name.toLowerCase();
                    if (n.startsWith("spring.ai.") || n.startsWith("app.github.") || n.startsWith("spring.security.oauth2.")
                            || n.startsWith("app.actions.") || n.startsWith("spring.datasource.") || n.startsWith("spring.flyway.")
                            || n.startsWith("spring.data.redis.")) {
                        effective.computeIfAbsent(name, k -> resolve(environment, k));
                    }
                }
            }
        }
        for (String key : REQUIRED_LOOPBACK) {
            effective.put(key, resolve(environment, key));
        }
        for (String key : new String[]{"spring.datasource.url", "spring.flyway.clean-disabled", "spring.flyway.url",
                "spring.data.redis.host", "spring.data.redis.port", "spring.data.redis.url"}) {
            effective.put(key, resolve(environment, key));
        }
        E2eSafetyGuards.requireLoopbackProviders(effective, REQUIRED_LOOPBACK);
        E2eSafetyGuards.requireDatasourceProperties(effective, dbUrl);
        E2eSafetyGuards.requireRedisProperties(effective, redis);
    }

    /** Unresolvable placeholders become a marker that fails the loopback check (fail closed). */
    private static String resolve(ConfigurableEnvironment environment, String key) {
        try {
            return environment.getProperty(key);
        } catch (IllegalArgumentException e) {
            return "unresolvable://placeholder";
        }
    }

    static void precheckDatabase(E2eSafetyGuards.DatabaseTarget target, String url, String password, Path runDir) throws Exception {
        Properties info = new Properties();
        info.setProperty("user", DB_USER);
        info.setProperty("password", password);
        info.setProperty("connectTimeout", "5");
        try (Connection c = DriverManager.getConnection(url, info); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("SELECT current_database(), host(inet_server_addr()), inet_server_port(),"
                    + " current_setting('data_directory')")) {
                rs.next();
                E2eSafetyGuards.verifyDatabaseServer(target, rs.getString(1), rs.getString(2), (Integer) rs.getObject(3),
                        rs.getString(4), runDir);
            }
            try (ResultSet rs = s.executeQuery("SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
                    + " WHERE n.nspname = 'public'")) {
                rs.next();
                E2eSafetyGuards.requireEmptyDatabase(rs.getLong(1));
            }
        }
    }

    static void precheckRedis(E2eSafetyGuards.RedisTarget target, String expectedRunId) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), target.port()), 2000);
            socket.setSoTimeout(2000);
            OutputStream out = socket.getOutputStream();
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out.write("*1\r\n$4\r\nPING\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String ping = in.readLine();
            out.write("*1\r\n$6\r\nDBSIZE\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String dbsize = in.readLine();
            out.write("*2\r\n$4\r\nINFO\r\n$6\r\nserver\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String header = in.readLine();                     // $<length>
            String runId = null;
            if (header != null && header.startsWith("$")) {
                int length = Integer.parseInt(header.substring(1));
                char[] body = new char[length];
                int read = 0;
                while (read < length) {
                    int n = in.read(body, read, length - read);
                    if (n < 0) {
                        break;
                    }
                    read += n;
                }
                for (String line : new String(body, 0, read).split("\r\n")) {
                    if (line.startsWith("run_id:")) {
                        runId = line.substring("run_id:".length()).strip();
                    }
                }
            }
            E2eSafetyGuards.verifyRedisReplies(ping, dbsize, runId, expectedRunId);
        }
    }

    static void watchForStop(ConfigurableApplicationContext ctx, Path runDir) {
        Thread watcher = new Thread(() -> {
            Path stop = runDir.resolve(STOP_FILE);
            while (ctx.isActive()) {
                if (Files.exists(stop)) {
                    E2eHandoff.deleteAll(runDir);
                    System.exit(SpringApplication.exit(ctx, () -> 0));
                }
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }, "e2e-stop-watcher");
        watcher.setDaemon(false);
        watcher.start();
    }

    private static String requireEnv(Map<String, String> env, String key) {
        String v = env.get(key);
        if (v == null || v.isBlank()) {
            throw new E2eSafetyGuards.Refused(key + " is not set (the orchestrator provides it)");
        }
        return v;
    }

    static String random(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        return Base64.getEncoder().encodeToString(b);
    }
}
