package io.github.syedayan990.codesentinel.deploy;

import io.github.syedayan990.codesentinel.auth.LoginRedirects;
import io.github.syedayan990.codesentinel.auth.RefreshCookies;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What can be checked about deploy/nginx without running nginx or Docker. The config is parsed (comments
 * removed) and compared with the backend's REAL routes (every @RestController mapping, the OAuth paths, the cookie
 * paths): everything the browser must reach is proxied, nothing else is, the SSE stream is unbuffered, and the
 * security headers are on every location.
 */
class NginxConfigTest {

    private static final Path DIR = Path.of("deploy", "nginx");
    private static final Pattern LOCATION = Pattern.compile("location\\s+(=\\s+)?(\\S+)\\s*\\{([^}]*)}");

    private static String stripComments(String text) {
        return text.replaceAll("(?m)#.*$", "");
    }

    private static String config() throws IOException {
        return stripComments(Files.readString(DIR.resolve("codesentinel.conf")));
    }

    /** The http-only variant used inside the docker-compose "web" container. */
    private static String dockerConfig() throws IOException {
        return stripComments(Files.readString(DIR.resolve("docker/codesentinel.conf")));
    }

    /** location path (with "= " for exact matches) -> body. */
    private static Map<String, String> locations() throws IOException {
        return locations(config());
    }

    private static Map<String, String> locations(String config) {
        Map<String, String> out = new LinkedHashMap<>();
        Matcher m = LOCATION.matcher(config);
        while (m.find()) {
            out.put((m.group(1) == null ? "" : "= ") + m.group(2), m.group(3));
        }
        return out;
    }

    private static Map<String, String> proxied() throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        locations().forEach((k, v) -> {
            if (v.contains("proxy_pass")) {
                out.put(k, v);
            }
        });
        return out;
    }

    private static boolean reaches(String path, Map<String, String> proxied) {
        return proxied.keySet().stream().anyMatch(loc -> loc.startsWith("= ") ? loc.substring(2).equals(path)
                : path.startsWith(loc));
    }

    /** Every path of every @RestController in the application. */
    static List<String> controllerPaths() throws ClassNotFoundException {
        ClassPathScanningCandidateComponentProvider scan = new ClassPathScanningCandidateComponentProvider(false);
        scan.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        List<String> paths = new ArrayList<>();
        for (BeanDefinition bd : scan.findCandidateComponents("io.github.syedayan990.codesentinel")) {
            Class<?> type = Class.forName(bd.getBeanClassName());
            if (String.valueOf(type.getProtectionDomain().getCodeSource().getLocation()).contains("test-classes")) {
                continue;                                     // production controllers only, not test helpers
            }
            RequestMapping base = AnnotatedElementUtils.findMergedAnnotation(type, RequestMapping.class);
            String[] prefixes = base == null || base.path().length == 0 ? new String[]{""} : base.path();
            for (Method method : type.getDeclaredMethods()) {
                RequestMapping m = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                if (m == null) {
                    continue;
                }
                String[] subs = m.path().length == 0 ? new String[]{""} : m.path();
                for (String p : prefixes) {
                    for (String s : subs) {
                        paths.add(p + s);
                    }
                }
            }
        }
        return paths;
    }

    @Test
    void everyBackendRouteTheBrowserNeedsIsProxiedAndNothingElse() throws Exception {
        Map<String, String> proxied = proxied();
        assertThat(proxied.keySet()).containsExactlyInAnyOrder("= /api/chat/stream", "/api/", "/oauth2/", "/login/oauth2/");

        List<String> routes = controllerPaths();
        assertThat(routes).hasSizeGreaterThan(15).contains("/api/chat/stream", "/api/auth/refresh", "/api/me/observability");
        for (String route : routes) {
            assertThat(reaches(route, proxied)).as(route).isTrue();
        }
        // GitHub sign-in, the scope upgrade and the OAuth callback (application.yml redirect-uri)
        assertThat(reaches("/oauth2/authorization/github", proxied)).isTrue();
        assertThat(Files.readString(Path.of("src/main/resources/application.yml")))
                .contains("redirect-uri: \"{baseUrl}/login/oauth2/code/{registrationId}\"");
        assertThat(reaches("/login/oauth2/code/github", proxied)).isTrue();
        // the hand-off and refresh cookies are scoped to a proxied path
        assertThat(reaches(RefreshCookies.PATH + "/refresh", proxied)).isTrue();
        assertThat(LoginRedirects.COOKIE_PATH).isEqualTo(RefreshCookies.PATH).isEqualTo("/api/auth");
    }

    @Test
    void theManagementPortAndMcpAreNeverProxied() throws Exception {
        String all = config() + stripComments(Files.readString(DIR.resolve("snippets/codesentinel-proxy.conf")));
        assertThat(all).doesNotContain("8081");
        assertThat(locations().keySet()).noneMatch(l -> l.contains("/mcp") || l.contains("actuator"));
        assertThat(all).doesNotContain("/mcp").doesNotContain("actuator");
        Matcher upstream = Pattern.compile("upstream\\s+codesentinel_backend\\s*\\{([^}]*)}").matcher(all);
        assertThat(upstream.find()).isTrue();
        assertThat(upstream.group(1)).containsPattern("server\\s+[^;]+:8080;");
        assertThat(proxied().values()).allMatch(b -> b.contains("proxy_pass http://codesentinel_backend;"));
    }

    @Test
    void theSseStreamIsUnbufferedUncompressedAndMayRunLong() throws Exception {
        String sse = locations().get("= /api/chat/stream");
        assertThat(sse).contains("proxy_buffering off;").contains("proxy_cache off;").contains("gzip off;");
        Matcher t = Pattern.compile("proxy_read_timeout\\s+(\\d+)s;").matcher(sse);
        assertThat(t.find()).isTrue();
        assertThat(Integer.parseInt(t.group(1))).isGreaterThanOrEqualTo(130);   // spring.mvc.async.request-timeout
        assertThat(config()).containsPattern("gzip_types[^;]*;").doesNotContain("text/event-stream");
        assertThat(config()).doesNotContain("proxy_ignore_headers");             // X-Accel-Buffering is honoured
    }

    @Test
    void theSpaFallsBackToIndexAndCachesOnlyHashedAssets() throws Exception {
        Map<String, String> l = locations();
        assertThat(l.get("/")).contains("try_files $uri $uri/ /index.html;").contains("no-cache");
        assertThat(l.get("= /index.html")).contains("no-cache");
        assertThat(l.get("/assets/")).contains("max-age=31536000, immutable");
    }

    @Test
    void securityHeadersAreOnEveryLocationAndForwardedHeadersAreSetByTheProxy() throws Exception {
        for (Map.Entry<String, String> e : locations().entrySet()) {
            assertThat(e.getValue()).as(e.getKey()).contains("include /etc/nginx/snippets/codesentinel-security-headers.conf;");
        }
        for (Map.Entry<String, String> e : proxied().entrySet()) {
            assertThat(e.getValue()).as(e.getKey()).contains("include /etc/nginx/snippets/codesentinel-proxy.conf;");
        }
        String headers = stripComments(Files.readString(DIR.resolve("snippets/codesentinel-security-headers.conf")));
        assertThat(headers).contains("frame-ancestors 'none'").contains("default-src 'self'").contains("script-src 'self'")
                .contains("connect-src 'self'").contains("X-Content-Type-Options \"nosniff\"").contains("Referrer-Policy")
                .contains("Permissions-Policy \"camera=(), microphone=(self), geolocation=()\"")   // for voice input
                .doesNotContain("unsafe-inline").doesNotContain("unsafe-eval");
        String proxy = stripComments(Files.readString(DIR.resolve("snippets/codesentinel-proxy.conf")));
        assertThat(proxy).contains("X-Forwarded-Proto $scheme;").contains("X-Forwarded-Host $host;")
                .contains("X-Forwarded-Port $server_port;").contains("X-Forwarded-For $remote_addr;");
        assertThat(new TreeSet<>(locations().keySet())).doesNotContain("/api");     // "/api/" only, never "/api"
    }

    /**
     * The docker-compose config must route exactly like production (so every check above holds for it too):
     * the same location blocks, word for word, an upstream on the compose service's port 8080, plain http on port 80
     * only, and no path to the management port or /mcp.
     */
    @Test
    void theDockerComposeConfigRoutesExactlyLikeProduction() throws Exception {
        String docker = dockerConfig();
        Map<String, String> dockerLocations = locations(docker);
        Map<String, String> productionLocations = locations();
        assertThat(dockerLocations.keySet()).containsExactlyElementsOf(productionLocations.keySet());
        productionLocations.forEach((path, body) ->
                assertThat(normalise(dockerLocations.get(path))).as(path).isEqualTo(normalise(body)));

        Matcher upstream = Pattern.compile("upstream\\s+codesentinel_backend\\s*\\{([^}]*)}").matcher(docker);
        assertThat(upstream.find()).isTrue();
        assertThat(upstream.group(1)).containsPattern("server\\s+backend:8080;");
        assertThat(docker).containsPattern("listen\\s+80;").doesNotContain("443").doesNotContain("ssl")
                .doesNotContain("8081").doesNotContain("/mcp").doesNotContain("actuator");
        assertThat(docker).containsPattern("gzip_types[^;]*;").doesNotContain("text/event-stream")
                .doesNotContain("proxy_ignore_headers");
    }

    private static String normalise(String block) {
        return block == null ? null : block.strip().replaceAll("\\s+", " ");
    }
}
