package io.github.syedayan990.codesentinel.e2e;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Every E2E refusal rule, proven without any database, Redis, network or Spring context. */
class E2eSafetyGuardsTest {

    static final String RUN = "20261226-210000-ab12cd";
    static final String DB = "e2e_20261226_210000_ab12cd_migration_test";
    static final String URL = "jdbc:postgresql://127.0.0.1:15432/" + DB;

    @Test
    void runIdsAndDerivedNamesAreStrict() {
        assertThat(E2eSafetyGuards.databaseNameFor(RUN)).isEqualTo(DB);
        assertThat(E2eSafetyGuards.containerNameFor(RUN)).isEqualTo("cs-e2e-" + RUN);
        for (String bad : new String[]{null, "", "x", "20261226-210000-AB12CD", "20261226-210000-ab12cd;drop", "../20261226-210000-ab12cd"}) {
            assertThatThrownBy(() -> E2eSafetyGuards.requireRunId(bad)).isInstanceOf(E2eSafetyGuards.Refused.class);
        }
    }

    @Test
    void theOnlyAcceptedDatabaseIsThisRunsOwnOnTheE2ePort() {
        assertThat(E2eSafetyGuards.validateDatabaseUrl(URL, RUN)).isEqualTo(new E2eSafetyGuards.DatabaseTarget("127.0.0.1", 15432, DB));
        Map<String, String> refused = Map.ofEntries(
                Map.entry("jdbc:postgresql://127.0.0.1:5432/" + DB, "development database"),
                Map.entry("jdbc:postgresql://localhost:5432/codesentinel_db", "127.0.0.1"),
                Map.entry("jdbc:postgresql://127.0.0.1:55432/" + DB, "another integration test"),
                Map.entry("jdbc:postgresql://127.0.0.1:15432/codesentinel_db", "development database"),
                Map.entry("jdbc:postgresql://127.0.0.1:15432/e2e_20251226_210000_ab12cd_migration_test", "this run's"),
                Map.entry("jdbc:postgresql://127.0.0.1:15432/codesentinel_migration_test", "this run's"),
                Map.entry("jdbc:postgresql://127.0.0.1/" + DB, "explicitly"),
                Map.entry("jdbc:postgresql://localhost:15432/" + DB, "127.0.0.1"),
                Map.entry("jdbc:postgresql://db.example.com:15432/" + DB, "127.0.0.1"),
                Map.entry("jdbc:postgresql://u:p@127.0.0.1:15432/" + DB, "credentials"),
                Map.entry("jdbc:postgresql://127.0.0.1:15432/" + DB + "?ssl=false", "options"),
                Map.entry("jdbc:postgresql://127.0.0.1:15432,127.0.0.1:5432/" + DB, "several hosts"),
                Map.entry("jdbc:mysql://127.0.0.1:15432/" + DB, "must start with"),
                Map.entry("", "explicit override"));
        refused.forEach((url, reason) -> assertThatThrownBy(() -> E2eSafetyGuards.validateDatabaseUrl(url, RUN))
                .as(url).isInstanceOf(E2eSafetyGuards.Refused.class).hasMessageContaining(reason));
        assertThatThrownBy(() -> E2eSafetyGuards.validateDatabaseUrl(null, RUN)).isInstanceOf(E2eSafetyGuards.Refused.class);
    }

    @Test
    void theServerMustConfirmDatabasePortLoopbackAndThisRunsClusterDirectory(@TempDir Path temp) {
        var target = E2eSafetyGuards.validateDatabaseUrl(URL, RUN);
        Path runDir = temp.resolve("cs-e2e-" + RUN);
        String data = runDir.resolve("pg").resolve("data").toString();
        assertThatCode(() -> E2eSafetyGuards.verifyDatabaseServer(target, DB, "127.0.0.1", 15432, data, runDir)).doesNotThrowAnyException();
        assertThatThrownBy(() -> E2eSafetyGuards.verifyDatabaseServer(target, "codesentinel_db", "127.0.0.1", 15432, data, runDir))
                .hasMessageContaining("server reports database");
        assertThatThrownBy(() -> E2eSafetyGuards.verifyDatabaseServer(target, DB, "10.0.0.5", 15432, data, runDir))
                .hasMessageContaining("loopback");
        assertThatThrownBy(() -> E2eSafetyGuards.verifyDatabaseServer(target, DB, "127.0.0.1", 5432, data, runDir))
                .hasMessageContaining("port");
        assertThatThrownBy(() -> E2eSafetyGuards.verifyDatabaseServer(target, DB, "127.0.0.1", 15432, temp.resolve("other").toString(), runDir))
                .hasMessageContaining("not this run's cluster");
        assertThatCode(() -> E2eSafetyGuards.requireEmptyDatabase(0)).doesNotThrowAnyException();
        assertThatThrownBy(() -> E2eSafetyGuards.requireEmptyDatabase(3)).hasMessageContaining("not empty");
    }

    @Test
    void datasourceMustBeTheExplicitOverrideWithFlywayCleanDisabled() {
        Map<String, String> ok = Map.of("spring.datasource.url", URL, "spring.flyway.clean-disabled", "true");
        assertThatCode(() -> E2eSafetyGuards.requireDatasourceProperties(ok, URL)).doesNotThrowAnyException();
        assertThatThrownBy(() -> E2eSafetyGuards.requireDatasourceProperties(Map.of("spring.datasource.url", URL), URL))
                .hasMessageContaining("clean-disabled");
        assertThatThrownBy(() -> E2eSafetyGuards.requireDatasourceProperties(
                Map.of("spring.datasource.url", "jdbc:postgresql://localhost:5432/codesentinel_db", "spring.flyway.clean-disabled", "true"), URL))
                .hasMessageContaining("explicit E2E override");
        Map<String, String> redirected = new HashMap<>(ok);
        redirected.put("spring.flyway.url", "jdbc:postgresql://localhost:5432/codesentinel_db");
        assertThatThrownBy(() -> E2eSafetyGuards.requireDatasourceProperties(redirected, URL)).hasMessageContaining("flyway.url");
    }

    @Test
    void redisMustBeTheRunsContainerOnTheE2ePortNeverTheApplicationOrDefaultRedis() {
        var target = E2eSafetyGuards.validateRedisTarget("127.0.0.1", 16379, null);
        assertThat(target).isEqualTo(new E2eSafetyGuards.RedisTarget("127.0.0.1", 16379));
        assertThatThrownBy(() -> E2eSafetyGuards.validateRedisTarget("127.0.0.1", 6380, null)).hasMessageContaining("application Redis");
        assertThatThrownBy(() -> E2eSafetyGuards.validateRedisTarget("127.0.0.1", 6379, null)).hasMessageContaining("default Redis");
        assertThatThrownBy(() -> E2eSafetyGuards.validateRedisTarget("127.0.0.1", 56379, null)).hasMessageContaining("another integration test");
        assertThatThrownBy(() -> E2eSafetyGuards.validateRedisTarget("127.0.0.1", 16379, "16379")).hasMessageContaining("REDIS_PORT");
        assertThatThrownBy(() -> E2eSafetyGuards.validateRedisTarget("localhost", 16379, null)).hasMessageContaining("127.0.0.1");
        assertThatThrownBy(() -> E2eSafetyGuards.validateRedisTarget("redis.example.com", 16379, null)).hasMessageContaining("127.0.0.1");
        assertThatThrownBy(() -> E2eSafetyGuards.validateRedisTarget("127.0.0.1", 16380, null)).hasMessageContaining("E2E port");

        String runId = "a".repeat(40);
        assertThatCode(() -> E2eSafetyGuards.verifyRedisReplies("+PONG", ":0", runId, runId)).doesNotThrowAnyException();
        assertThatThrownBy(() -> E2eSafetyGuards.verifyRedisReplies("-NOAUTH Authentication required.", ":0", runId, runId)).hasMessageContaining("PONG");
        assertThatThrownBy(() -> E2eSafetyGuards.verifyRedisReplies("+PONG", ":12", runId, runId)).hasMessageContaining("not empty");
        assertThatThrownBy(() -> E2eSafetyGuards.verifyRedisReplies("+PONG", ":0", "b".repeat(40), runId)).hasMessageContaining("not the container");
        assertThatThrownBy(() -> E2eSafetyGuards.verifyRedisReplies("+PONG", ":0", runId, null)).hasMessageContaining("run_id");

        assertThatCode(() -> E2eSafetyGuards.requireRedisProperties(Map.of("spring.data.redis.host", "127.0.0.1", "spring.data.redis.port", "16379"), target))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> E2eSafetyGuards.requireRedisProperties(Map.of("spring.data.redis.host", "127.0.0.1", "spring.data.redis.port", "6380"), target))
                .hasMessageContaining("do not point");
        assertThatThrownBy(() -> E2eSafetyGuards.requireRedisProperties(Map.of("spring.data.redis.host", "127.0.0.1", "spring.data.redis.port", "16379",
                "spring.data.redis.url", "redis://127.0.0.1:6380"), target)).hasMessageContaining("url");
    }

    @Test
    void everyProviderEndpointMustBeLoopback() {
        Map<String, String> effective = new HashMap<>(Map.of(
                "spring.ai.openai.base-url", "http://127.0.0.1:50001",
                "app.github.api-url", "http://127.0.0.1:50002",
                "app.actions.scope-upgrade-url", "http://127.0.0.1:18080/oauth2/authorization/github",
                "spring.security.oauth2.client.provider.github.token-uri", "http://127.0.0.1:50002/login/oauth/access_token"));
        Set<String> required = Set.of("spring.ai.openai.base-url", "app.github.api-url", "app.actions.scope-upgrade-url");
        assertThatCode(() -> E2eSafetyGuards.requireLoopbackProviders(effective, required)).doesNotThrowAnyException();

        for (String bad : new String[]{"https://api.openai.com", "https://api.github.com", "http://127.0.0.1.example.com", "http://user@127.0.0.1:1",
                "ftp://127.0.0.1", "http://10.0.0.1:80", "javascript:alert(1)"}) {
            Map<String, String> changed = new HashMap<>(effective);
            changed.put("spring.ai.openai.chat.base-url", bad);
            assertThatThrownBy(() -> E2eSafetyGuards.requireLoopbackProviders(changed, required)).as(bad)
                    .isInstanceOf(E2eSafetyGuards.Refused.class);
        }
        // an optional key left blank falls back to the required (verified) base-url, so it is accepted
        Map<String, String> blankOptional = new HashMap<>(effective);
        blankOptional.put("spring.ai.openai.chat.base-url", " ");
        assertThatCode(() -> E2eSafetyGuards.requireLoopbackProviders(blankOptional, required)).doesNotThrowAnyException();
        Map<String, String> missing = new HashMap<>(effective);
        missing.remove("app.github.api-url");
        assertThatThrownBy(() -> E2eSafetyGuards.requireLoopbackProviders(missing, required)).hasMessageContaining("not set");
        Map<String, String> oauth = new HashMap<>(effective);
        oauth.put("spring.security.oauth2.client.provider.github.authorization-uri", "https://github.com/login/oauth/authorize");
        assertThatThrownBy(() -> E2eSafetyGuards.requireLoopbackProviders(oauth, required)).hasMessageContaining("non-loopback");
    }

    @Test
    void onlyThePlainInboundMcpServerPathIsExempt() {
        Map<String, String> effective = new HashMap<>(Map.of("spring.ai.openai.base-url", "http://127.0.0.1:50001"));
        Set<String> required = Set.of("spring.ai.openai.base-url");
        Map<String, String> server = new HashMap<>(effective);
        server.put("spring.ai.mcp.server.streamable-http.mcp-endpoint", "/mcp");
        assertThatCode(() -> E2eSafetyGuards.requireLoopbackProviders(server, required)).doesNotThrowAnyException();

        for (String bad : new String[]{"https://example.com/mcp", "//example.com/mcp", "mcp", "/mcp?x=http://example.com", "file:///mcp"}) {
            Map<String, String> changed = new HashMap<>(effective);
            changed.put("spring.ai.mcp.server.streamable-http.mcp-endpoint", bad);
            assertThatThrownBy(() -> E2eSafetyGuards.requireLoopbackProviders(changed, required)).as(bad)
                    .isInstanceOf(E2eSafetyGuards.Refused.class);
        }
        // MCP CLIENT endpoints are outbound and never exempt, even as a path
        Map<String, String> client = new HashMap<>(effective);
        client.put("spring.ai.mcp.client.streamable-http.connections.x.endpoint", "/mcp");
        assertThatThrownBy(() -> E2eSafetyGuards.requireLoopbackProviders(client, required)).isInstanceOf(E2eSafetyGuards.Refused.class);
    }

    @Test
    void realCredentialsInTheEnvironmentStopTheHarness() {
        assertThatCode(() -> E2eSafetyGuards.requireCleanEnvironment(Map.of("PATH", "x", "TEMP", "y"))).doesNotThrowAnyException();
        for (String key : new String[]{"OPENAI_API_KEY", "OPENAI_BASE_URL", "DB_PASSWORD", "DB_URL", "REDIS_PASSWORD", "GITHUB_TOKEN",
                "SPRING_DATASOURCE_URL", "SPRING_AI_OPENAI_API_KEY", "JWT_SECRET", "TOKEN_ENC_KEY", "APP_GITHUB_API_URL"}) {
            assertThatThrownBy(() -> E2eSafetyGuards.requireCleanEnvironment(Map.of(key, "value"))).as(key)
                    .hasMessageContaining(key).hasMessageNotContaining("value");
        }
    }

    @Test
    void portsInUseAreRefusedAndNothingIsStopped() throws IOException {
        try (ServerSocket busy = new ServerSocket()) {
            busy.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            int port = busy.getLocalPort();
            assertThat(E2eSafetyGuards.isFree(port)).isFalse();
            assertThatThrownBy(() -> E2eSafetyGuards.requireFreePorts(port)).hasMessageContaining("in use");
            assertThat(busy.isBound()).as("the occupying socket is left alone").isTrue();
        }
    }

    @Test
    void theRunDirectoryMustBeThisRunsAndHoldNoLeftoverHandoff(@TempDir Path temp) throws IOException {
        Path runDir = Files.createDirectory(temp.resolve("cs-e2e-" + RUN));
        assertThat(E2eSafetyGuards.requireRunDirectory(temp, RUN, runDir)).isEqualTo(runDir.toAbsolutePath().normalize());
        assertThatThrownBy(() -> E2eSafetyGuards.requireRunDirectory(temp, RUN, temp.resolve("elsewhere"))).hasMessageContaining("must be");
        assertThatThrownBy(() -> E2eSafetyGuards.requireRunDirectory(temp, "20261226-210000-ffffff", temp.resolve("cs-e2e-20261226-210000-ffffff")))
                .hasMessageContaining("does not exist");
        Files.writeString(runDir.resolve(E2eHandoff.HANDOFF_FILE), "{}");
        assertThatThrownBy(() -> E2eSafetyGuards.requireRunDirectory(temp, RUN, runDir)).hasMessageContaining("crash-recovery");
    }
}
