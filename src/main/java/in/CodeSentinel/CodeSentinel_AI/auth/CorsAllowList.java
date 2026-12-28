package in.CodeSentinel.CodeSentinel_AI.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Phase L2: optional CORS for split deployments ({@code APP_CORS_ALLOWED_ORIGINS}, comma separated). The default is
 * EMPTY = disabled: the app is same-origin behind the reverse proxy and needs no CORS at all.
 *
 * <p>When set, only {@code /api/**} answers CORS, only for exactly the listed origins (scheme://host[:port], no path,
 * no wildcard), with credentials. {@code *} or an invalid origin fails startup, so "any origin with credentials" is
 * impossible. Note that the refresh cookie is SameSite=Strict: a frontend on another SITE cannot use it (same-site
 * subdomains can); see docs/deployment.md.
 */
@Component
public class CorsAllowList {

    static final List<String> METHODS = List.of("GET", "POST", "DELETE", "OPTIONS");
    static final List<String> HEADERS = List.of(HttpHeaders.AUTHORIZATION, HttpHeaders.CONTENT_TYPE, HttpHeaders.ACCEPT,
            AuthExchangeController.HEADER, RefreshCookies.HEADER);
    static final List<String> EXPOSED = List.of(HttpHeaders.RETRY_AFTER, HttpHeaders.LOCATION);

    private final List<String> origins;

    public CorsAllowList(@Value("${app.cors.allowed-origins:}") String allowedOrigins) {
        this.origins = parse(allowedOrigins);
    }

    public boolean enabled() {
        return !origins.isEmpty();
    }

    public List<String> origins() {
        return origins;
    }

    /** CORS for /api/** with the listed origins and credentials (only meaningful when {@link #enabled()}). */
    public CorsConfigurationSource source() {
        CorsConfiguration c = new CorsConfiguration();
        c.setAllowedOrigins(origins);
        c.setAllowedMethods(METHODS);
        c.setAllowedHeaders(HEADERS);
        c.setExposedHeaders(EXPOSED);
        c.setAllowCredentials(true);
        c.setMaxAge(Duration.ofMinutes(10));
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", c);
        return source;
    }

    static List<String> parse(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String raw : value.split(",")) {
            String o = raw.strip();
            if (o.isEmpty()) {
                continue;
            }
            if (o.contains("*")) {
                throw new IllegalArgumentException("app.cors.allowed-origins must list exact origins; '*' is not allowed");
            }
            String normal = RefreshCookies.origin(o);
            String trimmed = o.endsWith("/") ? o.substring(0, o.length() - 1) : o;
            if (normal == null || !normal.equalsIgnoreCase(trimmed)) {
                throw new IllegalArgumentException(
                        "app.cors.allowed-origins entries must be scheme://host[:port] without a path: " + o);
            }
            out.add(normal);
        }
        return new ArrayList<>(out);
    }
}
