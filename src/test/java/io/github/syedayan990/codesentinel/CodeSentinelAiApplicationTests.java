package io.github.syedayan990.codesentinel;

import io.github.syedayan990.codesentinel.indexing.IndexingWorker;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Full application-context smoke test, isolated from every real resource.
 *
 * <p>Opt-in: it runs only when {@code -Dcodesentinel.context.test.url} names a DISPOSABLE local
 * PostgreSQL database (pgvector installed) whose name ends in {@code _context_test}. Flyway migrates
 * that database; {@code codesentinel_db} is refused. The user comes from
 * {@code -Dcodesentinel.context.test.user}, the optional password only from the environment variable
 * {@code CODESENTINEL_CONTEXT_TEST_PASSWORD}.
 *
 * <p>Production secrets are never used: the JWT secret and token encryption key are generated fresh for
 * each run, and OpenAI / GitHub credentials are inert placeholders (nothing calls them during startup).
 * Redis points at a closed loopback port and the indexing worker (whose startup recovery rewrites Redis
 * queues and requeues jobs) is replaced by a mock, so a running dev instance is never disturbed.
 *
 * <pre>
 * .\mvnw.cmd -o test "-Dtest=CodeSentinelAiApplicationTests"
 *     "-Dcodesentinel.context.test.url=jdbc:postgresql://localhost:55433/codesentinel_context_test"
 *     "-Dcodesentinel.context.test.user=..."
 * </pre>
 */
class CodeSentinelAiApplicationTests {

    static final String URL_PROPERTY = "codesentinel.context.test.url";
    static final String USER_PROPERTY = "codesentinel.context.test.user";
    static final String PASSWORD_ENV = "CODESENTINEL_CONTEXT_TEST_PASSWORD";

    /** Loopback host, optional port, and a database name that must end in _context_test. Nothing else. */
    private static final Pattern DISPOSABLE_URL = Pattern.compile(
            "jdbc:postgresql://(localhost|127\\.0\\.0\\.1|\\[::1\\])(:[0-9]{1,5})?/[a-z0-9_]+_context_test");

    static String requireDisposableUrl(String url) {
        if (url == null || !DISPOSABLE_URL.matcher(url).matches()
                || url.toLowerCase(Locale.ROOT).contains("codesentinel_db")) {
            throw new IllegalStateException(URL_PROPERTY
                    + " must be jdbc:postgresql://localhost[:port]/<name>_context_test (a disposable database)");
        }
        return url;
    }

    private static String randomBase64(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        return Base64.getEncoder().encodeToString(b);
    }

    // ------------------------------------------------------------------ guard (always runs, no connection)

    @Test
    void onlyALocalDisposableContextTestDatabaseIsAccepted() {
        assertThat(requireDisposableUrl("jdbc:postgresql://localhost:55433/codesentinel_context_test"))
                .endsWith("_context_test");
        for (String refused : new String[]{
                null,
                "jdbc:postgresql://localhost:5432/codesentinel_db",
                "jdbc:postgresql://localhost:5432/codesentinel_db_context_test",
                "jdbc:postgresql://db.example.com:5432/x_context_test",
                "jdbc:postgresql://localhost:5432/x_context_test?currentSchema=public",
                "jdbc:postgresql://localhost:5432/x_migration_test",
                "jdbc:postgresql://localhost,otherhost/x_context_test"}) {
            assertThatThrownBy(() -> requireDisposableUrl(refused)).isInstanceOf(IllegalStateException.class);
        }
    }

    // ------------------------------------------------------------------ full context (opt-in)

    @Nested
    @SpringBootTest
    @EnabledIfSystemProperty(named = URL_PROPERTY, matches = ".+")
    class DisposableContext {

        /** Startup recovery of the real worker would rewrite Redis queues; never run it here. */
        @MockitoBean
        IndexingWorker indexingWorker;

        @DynamicPropertySource
        static void isolatedProperties(DynamicPropertyRegistry r) {
            String url = requireDisposableUrl(System.getProperty(URL_PROPERTY));
            String user = System.getProperty(USER_PROPERTY);
            if (user == null || user.isBlank()) {
                throw new IllegalStateException(USER_PROPERTY + " is required");
            }
            String password = System.getenv(PASSWORD_ENV);

            r.add("spring.datasource.url", () -> url);
            r.add("spring.datasource.username", () -> user);
            r.add("spring.datasource.password", () -> password == null ? "" : password);

            // test-only secrets: generated per run, never the production values
            String jwt = randomBase64(48);
            String tokenKey = randomBase64(32);
            r.add("app.jwt.secret", () -> jwt);
            r.add("app.crypto.token-key", () -> tokenKey);

            // inert external credentials; nothing is called while the context starts
            r.add("spring.ai.openai.api-key", () -> "test-not-a-real-key");
            r.add("spring.security.oauth2.client.registration.github.client-id", () -> "test-client-id");
            r.add("spring.security.oauth2.client.registration.github.client-secret", () -> "test-client-secret");

            // Redis: a closed loopback port, so the dev Redis is never reached
            r.add("spring.data.redis.host", () -> "127.0.0.1");
            r.add("spring.data.redis.port", () -> "1");
            r.add("spring.data.redis.password", () -> "");

            r.add("server.port", () -> "0");
        }

        @Test
        void contextLoads() {
        }
    }
}
