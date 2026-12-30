package io.github.syedayan990.codesentinel.e2e;

import io.github.syedayan990.codesentinel.auth.JwtProperties;
import io.github.syedayan990.codesentinel.auth.JwtService;
import io.github.syedayan990.codesentinel.user.UserRepository;
import io.github.syedayan990.codesentinel.vault.TokenVault;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.transaction.PlatformTransactionManager;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * The test-only additions to the REAL application context of the E2E run (registered explicitly as a source by
 * {@link E2eBackendApplication}; excluded from component scanning by {@link TestClassesExcludeFilter}).
 *
 * <p>It adds no controller, filter or security rule. On ApplicationReadyEvent it re-verifies the database and Redis
 * the running application is actually connected to, refuses foreign test beans, seeds the disposable database,
 * starts the inspection server and finally writes the hand-off file (which is what the orchestrator waits for).
 * Any failure stops the application.
 */
@TestConfiguration(proxyBeanMethods = false)
public class E2eHarnessConfiguration {

    private static final Logger log = LoggerFactory.getLogger(E2eHarnessConfiguration.class);
    static final String E2E_PACKAGE = E2eHarnessConfiguration.class.getPackageName();

    /** Keeps every class compiled into target/test-classes (other tests' configurations) out of component scanning. */
    public static final class TestClassesExcludeFilter extends TypeExcludeFilter {
        @Override
        public boolean match(MetadataReader reader, MetadataReaderFactory factory) throws IOException {
            String url = reader.getResource().getURL().toString().replace('\\', '/');
            return url.contains("/test-classes/");
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof TestClassesExcludeFilter;
        }

        @Override
        public int hashCode() {
            return TestClassesExcludeFilter.class.hashCode();
        }
    }

    @Bean
    ApplicationListener<ApplicationReadyEvent> e2eHarnessReady(E2eRuntime runtime, JdbcTemplate jdbc, PlatformTransactionManager tx,
                                                               RedisConnectionFactory redis, UserRepository users, TokenVault vault,
                                                               JwtService jwtService, JwtEncoder jwtEncoder, JwtProperties jwtProperties) {
        return event -> {
            ConfigurableApplicationContext ctx = event.getApplicationContext();
            try {
                verifyNoForeignTestBeans(ctx);
                verifyConnectedDatabase(runtime, jdbc);
                verifyConnectedRedis(runtime, redis);
                E2eSeedAndTokens.Seeded seeded = E2eSeedAndTokens.seed(jdbc, users, vault, jwtService, jwtProperties);
                long expiryUser = seeded.userIds().get(E2eFixtures.SHORT_TOKEN_USER);
                E2eInspectionServer inspection = new E2eInspectionServer(runtime.inspectionSecret(), jdbc, tx, redis,
                        runtime.gitHub(), runtime.openAi(), runtime.selfTest(), login -> {
                            writeShortToken(runtime.runDir(), login, E2eSeedAndTokens.shortLived(jwtEncoder, jwtProperties, users, expiryUser));
                            return 20;
                        });
                runtime.onClose(inspection);
                writeHandoff(runtime, seeded, inspection);
                if (manualMode()) {
                    watchForReissue(runtime, seeded, inspection, users, jwtService);
                }
                log.info("E2E harness ready (run {}): app 127.0.0.1:{}, {} users seeded; hand-off written to the run directory",
                        runtime.runId(), E2eSafetyGuards.APP_PORT, seeded.userIds().size());
            } catch (Exception | Error e) {
                log.error("E2E harness refused to continue: {}", e.getMessage());
                E2eHandoff.deleteAll(runtime.runDir());
                System.exit(SpringApplication.exit(ctx, () -> 3));
            }
        };
    }

    /** Only the E2E package may contribute beans from test classes. */
    static void verifyNoForeignTestBeans(ConfigurableApplicationContext ctx) {
        List<String> foreign = new ArrayList<>();
        var factory = ctx.getBeanFactory();
        for (String name : factory.getBeanDefinitionNames()) {
            String className = factory.getBeanDefinition(name).getBeanClassName();
            if (className == null) {
                Class<?> type = factory.getType(name, false);
                className = type == null ? null : type.getName();
            }
            if (className == null || className.startsWith(E2E_PACKAGE + ".") || className.startsWith(E2E_PACKAGE + "$")) {
                continue;
            }
            try {
                Class<?> type = Class.forName(className, false, ctx.getClassLoader());
                var source = type.getProtectionDomain().getCodeSource();
                String where = source == null || source.getLocation() == null ? "" : source.getLocation().toString().replace('\\', '/');
                if (where.contains("/test-classes/")) {
                    foreign.add(className);
                }
            } catch (ClassNotFoundException | LinkageError ignored) {
                // generated or synthetic types are not test classes
            }
        }
        if (!foreign.isEmpty()) {
            throw new E2eSafetyGuards.Refused("test classes outside the E2E harness entered the context: " + foreign);
        }
    }

    static void verifyConnectedDatabase(E2eRuntime runtime, JdbcTemplate jdbc) {
        Map<String, Object> row = jdbc.queryForMap("SELECT current_database() AS db, host(inet_server_addr()) AS addr,"
                + " inet_server_port() AS port, current_setting('data_directory') AS data");
        E2eSafetyGuards.verifyDatabaseServer(runtime.database(), (String) row.get("db"), (String) row.get("addr"),
                (Integer) row.get("port"), (String) row.get("data"), runtime.runDir());
    }

    static void verifyConnectedRedis(E2eRuntime runtime, RedisConnectionFactory redis) {
        try (RedisConnection c = redis.getConnection()) {
            Properties info = c.serverCommands().info("server");
            String runId = info == null ? null : info.getProperty("run_id");
            if (runId == null || !runId.equals(runtime.redisRunId())) {
                throw new E2eSafetyGuards.Refused("the application's Redis connection is not the run's container");
            }
        }
    }

    static void writeHandoff(E2eRuntime runtime, E2eSeedAndTokens.Seeded seeded, E2eInspectionServer inspection) throws IOException {
        Map<String, Object> users = new LinkedHashMap<>();
        seeded.tokens().forEach((login, token) -> users.put(login, Map.of("userId", seeded.userIds().get(login), "token", token)));
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("version", 1);
        content.put("runId", runtime.runId());
        content.put("createdAt", Instant.now().toString());
        content.put("appBaseUrl", "http://127.0.0.1:" + E2eSafetyGuards.APP_PORT);
        content.put("viteBaseUrl", "http://127.0.0.1:" + E2eSafetyGuards.VITE_PORT);
        content.put("inspectionUrl", inspection.baseUrl());
        content.put("inspectionSecret", runtime.inspectionSecret());
        content.put("fakeGitHubUrl", runtime.gitHub().baseUrl());
        content.put("fakeOpenAiUrl", runtime.openAi().baseUrl());
        content.put("users", users);
        content.put("wrongSecretToken", seeded.wrongSecretToken());
        E2eHandoff.write(runtime.runDir(), E2eHandoff.HANDOFF_FILE, content);
    }

    /** Set only by scripts/e2e/start-manual.ps1; the automated run never sets it. */
    static final String ENV_MANUAL = "CODESENTINEL_E2E_MANUAL";
    static final String REISSUE_FILE = "reissue.request";

    static boolean manualMode() {
        return "1".equals(System.getenv(ENV_MANUAL));
    }

    /**
     * Manual exploration only: when the owner creates {@code reissue.request} in the restricted run directory, fresh
     * tokens (same issuer, key and normal expiry) are issued with the application's own {@link JwtService} and the
     * owner-only hand-off file is rewritten. No endpoint is added and no expiry is extended.
     */
    static void watchForReissue(E2eRuntime runtime, E2eSeedAndTokens.Seeded seeded, E2eInspectionServer inspection,
                                UserRepository users, JwtService jwtService) {
        Path request = runtime.runDir().resolve(REISSUE_FILE);
        Thread watcher = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    if (java.nio.file.Files.deleteIfExists(request)) {
                        Map<String, String> fresh = new LinkedHashMap<>();
                        seeded.userIds().forEach((login, id) -> fresh.put(login, jwtService.issue(users.findById(id).orElseThrow()).accessToken()));
                        writeHandoff(runtime, new E2eSeedAndTokens.Seeded(seeded.userIds(), Map.copyOf(fresh), seeded.wrongSecretToken()), inspection);
                        log.info("E2E manual session: tokens re-issued (hand-off rewritten in the run directory)");
                    }
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    log.warn("E2E manual session: token re-issue failed: {}", e.getClass().getSimpleName());
                }
            }
        }, "e2e-manual-reissue");
        watcher.setDaemon(true);
        watcher.start();
    }

    static void writeShortToken(Path runDir, String login, String token) {
        try {
            E2eHandoff.write(runDir, E2eHandoff.SHORT_TOKEN_FILE, Map.of("login", login, "token", token,
                    "issuedAt", Instant.now().toString(), "expiresInSeconds", 20));
        } catch (IOException e) {
            throw new IllegalStateException("could not write the short-lived token file", e);
        }
    }
}
