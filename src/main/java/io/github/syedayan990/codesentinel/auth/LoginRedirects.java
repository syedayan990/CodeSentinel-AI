package io.github.syedayan990.codesentinel.auth;

import org.springframework.http.ResponseCookie;

import java.net.URI;
import java.time.Duration;
import java.util.Set;

/**
 * Where the browser goes after the GitHub OAuth callback, and the hand-off cookie that goes with it.
 *
 * <p>The frontend base URL comes only from configuration ({@code app.frontend.base-url}), never from the request,
 * so the callback can't be turned into an open redirect. Error redirects carry a fixed, allowlisted error code
 * and nothing else.
 */
public final class LoginRedirects {

    /** HttpOnly cookie holding the single-use hand-off code (see {@link LoginHandoffStore}). */
    public static final String COOKIE = "CS_LOGIN_HANDOFF";

    /** Sent only to the exchange endpoint (on the frontend origin through the dev proxy, or same-origin in production). */
    public static final String COOKIE_PATH = "/api/auth";

    public static final String ERROR_DENIED = "github_access_denied";
    public static final String ERROR_FAILED = "github_login_failed";
    static final Set<String> ERRORS = Set.of(ERROR_DENIED, ERROR_FAILED);

    private final String frontendBaseUrl;
    private final boolean secureCookie;

    public LoginRedirects(String frontendBaseUrl, boolean secureCookie) {
        this.frontendBaseUrl = validate(frontendBaseUrl);
        this.secureCookie = secureCookie;
    }

    /** The frontend route that redeems the hand-off cookie. */
    public String callbackUrl() {
        return frontendBaseUrl + "/#/auth/callback";
    }

    /** The sign-in page with a fixed error code (an unknown code becomes the generic one). */
    public String errorUrl(String error) {
        String code = ERRORS.contains(error) ? error : ERROR_FAILED;
        return frontendBaseUrl + "/#/login?error=" + code;
    }

    public ResponseCookie handoffCookie(String code, Duration ttl) {
        return base(code).maxAge(ttl).build();
    }

    public ResponseCookie clearedCookie() {
        return base("").maxAge(Duration.ZERO).build();
    }

    private ResponseCookie.ResponseCookieBuilder base(String value) {
        return ResponseCookie.from(COOKIE, value)
                .httpOnly(true)
                .secure(secureCookie)
                .sameSite("Strict")
                .path(COOKIE_PATH);
    }

    static String validate(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("app.frontend.base-url is required");
        }
        String trimmed = url.strip();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("app.frontend.base-url is not a valid URL");
        }
        String scheme = uri.getScheme();
        if (!("http".equals(scheme) || "https".equals(scheme)) || uri.getHost() == null
                || uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException(
                    "app.frontend.base-url must be an absolute http(s) URL without query, fragment or credentials");
        }
        return trimmed;
    }
}
