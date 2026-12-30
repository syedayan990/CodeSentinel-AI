package io.github.syedayan990.codesentinel.config;

import io.github.syedayan990.codesentinel.action.ActionProperties;
import io.github.syedayan990.codesentinel.auth.LoginRedirects;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The real application.yml, resolved against a fake process environment (no Spring context, no database,
 * no Redis): every key comes from the environment, the defaults are the local ones, and an invalid URL fails startup
 * with a clear message.
 */
class ConfigFromEnvironmentTest {

    private static StandardEnvironment env(Map<String, Object> vars) throws IOException {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        Map<String, Object> all = new HashMap<>(Map.of("DB_USERNAME", "u", "DB_PASSWORD", "p"));
        all.putAll(vars);
        env.getPropertySources().addFirst(new MapPropertySource("fake-env", all));
        List<PropertySource<?>> yml = new YamlPropertySourceLoader().load("application.yml",
                new ClassPathResource("application.yml"));
        yml.forEach(env.getPropertySources()::addLast);
        return env;
    }

    @Test
    void theDefaultsAreTheLocalOnes() throws IOException {
        StandardEnvironment e = env(Map.of());
        assertThat(e.getProperty("spring.datasource.url")).isEqualTo("jdbc:postgresql://localhost:5432/codesentinel_db");
        assertThat(e.getProperty("spring.data.redis.password")).isEmpty();          // local Redis without a password
        assertThat(e.getProperty("app.frontend.base-url")).isEqualTo("http://localhost:5173");
        assertThat(e.getProperty("app.public-base-url")).isEqualTo("http://localhost:8080");
        assertThat(e.getProperty("app.actions.scope-upgrade-url"))
                .isEqualTo("http://localhost:8080/oauth2/authorization/github");
        assertThat(e.getProperty("app.auth.cookie-secure", Boolean.class)).isTrue();
        assertThat(e.getProperty("app.auth.refresh-ttl")).isEqualTo("7d");
        assertThat(e.getProperty("app.auth.session-max-age")).isEqualTo("30d");
        assertThat(e.getProperty("app.jwt.audience")).isEqualTo("codesentinel-api");
        assertThat(Binder.get(e).bind("app.actions", ActionProperties.class).get().scopeUpgradeUrl())
                .isEqualTo("http://localhost:8080/oauth2/authorization/github");
    }

    @Test
    void everyKeyComesFromTheEnvironment() throws IOException {
        StandardEnvironment e = env(Map.of(
                "DB_URL", "jdbc:postgresql://db.internal:5432/cs",
                "REDIS_PASSWORD", "redis-pass-from-env",
                "APP_PUBLIC_BASE_URL", "https://cs.example.com",
                "APP_FRONTEND_ORIGIN", "https://app.example.com",
                "FRONTEND_BASE_URL", "http://old.example.com",
                "AUTH_COOKIE_SECURE", "false",
                "AUTH_REFRESH_TTL", "3d"));
        assertThat(e.getProperty("spring.datasource.url")).isEqualTo("jdbc:postgresql://db.internal:5432/cs");
        assertThat(e.getProperty("spring.data.redis.password")).isEqualTo("redis-pass-from-env");
        assertThat(e.getProperty("app.frontend.base-url")).isEqualTo("https://app.example.com");   // new name wins
        assertThat(e.getProperty("app.auth.cookie-secure", Boolean.class)).isFalse();
        assertThat(e.getProperty("app.auth.refresh-ttl")).isEqualTo("3d");
        assertThat(Binder.get(e).bind("app.actions", ActionProperties.class).get().scopeUpgradeUrl())
                .isEqualTo("https://cs.example.com/oauth2/authorization/github");

        StandardEnvironment legacy = env(Map.of("FRONTEND_BASE_URL", "http://old.example.com"));
        assertThat(legacy.getProperty("app.frontend.base-url")).isEqualTo("http://old.example.com");
    }

    @Test
    void actuatorHealthShowsDetailsOnlyWhenAuthorizedAndKeepsTheSameExposure() throws IOException {
        // health details (the HTTP behaviour is tested in HealthDetailsSecurityTest)
        StandardEnvironment e = env(Map.of());
        assertThat(e.getProperty("management.endpoint.health.show-details")).isEqualTo("when-authorized");
        assertThat(e.getProperty("management.endpoint.health.show-components")).isEqualTo("when-authorized");
        assertThat(e.getProperty("management.endpoint.health.roles")).isEqualTo("PROMETHEUS_SCRAPE");
        assertThat(e.getProperty("management.endpoint.health.probes.enabled", Boolean.class)).isTrue();
        assertThat(e.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health,info,prometheus");
        assertThat(e.getProperty("management.server.port")).isEqualTo("8081");
    }

    @Test
    void forwardedHeadersAreOnByDefaultAndCorsIsOffByDefault() throws IOException {
        // reverse proxy and CORS
        StandardEnvironment e = env(Map.of());
        assertThat(e.getProperty("server.forward-headers-strategy")).isEqualTo("framework");
        assertThat(e.getProperty("app.cors.allowed-origins")).isEmpty();
        StandardEnvironment set = env(Map.of("SERVER_FORWARD_HEADERS_STRATEGY", "native",
                "APP_CORS_ALLOWED_ORIGINS", "https://app.example.com"));
        assertThat(set.getProperty("server.forward-headers-strategy")).isEqualTo("native");
        assertThat(set.getProperty("app.cors.allowed-origins")).isEqualTo("https://app.example.com");
    }

    @Test
    void anInvalidPublicBaseUrlOrFrontendOriginFailsStartupWithAClearMessage() throws IOException {
        StandardEnvironment plainHttp = env(Map.of("APP_PUBLIC_BASE_URL", "http://cs.example.com"));
        assertThatThrownBy(() -> Binder.get(plainHttp).bind("app.actions", ActionProperties.class))
                .isInstanceOf(BindException.class)
                .rootCause().hasMessageContaining("scope-upgrade-url must use HTTPS");

        StandardEnvironment bad = env(Map.of("APP_FRONTEND_ORIGIN", "javascript:alert(1)"));
        assertThatThrownBy(() -> new LoginRedirects(bad.getProperty("app.frontend.base-url"), true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("app.frontend.base-url must be an absolute http(s) URL");
    }
}
