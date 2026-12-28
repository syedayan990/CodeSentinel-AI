package in.CodeSentinel.CodeSentinel_AI.auth;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;

/**
 * Phase K: the refresh-token cookie and the CSRF rules of the cookie-authenticated endpoints
 * ({@code /api/auth/refresh}, {@code /api/auth/logout}).
 *
 * <p>Cookie {@value #COOKIE}: HttpOnly (script never sees it), Secure ({@code app.auth.cookie-secure}, default true),
 * SameSite=Strict (other sites cannot make the browser send it; the app's own refresh is a same-origin fetch made
 * after the page loaded, so Strict does not break reloads or the GitHub hand-off), Path=/api/auth (sent nowhere else),
 * Max-Age = the token's remaining lifetime.
 *
 * <p>CSRF, in depth: besides SameSite, every cookie request must carry {@value #HEADER}{@code : 1} (a custom header
 * forces a CORS preflight, which this backend never grants cross-origin) AND an {@code Origin} (or, if absent,
 * {@code Referer}) equal to the configured frontend origin. Otherwise 403.
 */
public final class RefreshCookies {

    public static final String COOKIE = "CS_REFRESH";
    public static final String PATH = "/api/auth";
    public static final String HEADER = "X-CodeSentinel-Refresh";

    private final boolean secure;
    private final String allowedOrigin;

    public RefreshCookies(String frontendBaseUrl, boolean secure) {
        this.allowedOrigin = origin(LoginRedirects.validate(frontendBaseUrl));
        this.secure = secure;
    }

    public ResponseCookie cookie(String token, Duration maxAge) {
        return base(token).maxAge(maxAge).build();
    }

    public ResponseCookie cleared() {
        return base("").maxAge(Duration.ZERO).build();
    }

    private ResponseCookie.ResponseCookieBuilder base(String value) {
        return ResponseCookie.from(COOKIE, value).httpOnly(true).secure(secure).sameSite("Strict").path(PATH);
    }

    /**
     * @throws ApiException 403 {@code CSRF_CHECK_FAILED} without the header or from another origin
     */
    public void requireSameOrigin(HttpServletRequest request) {
        if (!"1".equals(request.getHeader(HEADER))) {
            throw forbidden();
        }
        String origin = request.getHeader("Origin");
        if (origin == null || origin.isBlank() || "null".equals(origin)) {
            String referer = request.getHeader("Referer");
            origin = referer == null ? null : origin(referer);
        }
        if (origin == null || !allowedOrigin.equals(origin(origin))) {
            throw forbidden();
        }
    }

    String allowedOrigin() {
        return allowedOrigin;
    }

    /** scheme://host[:port], lower case, default ports dropped; null when not an absolute http(s) URL. */
    static String origin(String url) {
        try {
            URI u = URI.create(url.strip());
            String scheme = u.getScheme() == null ? null : u.getScheme().toLowerCase(Locale.ROOT);
            if (!("http".equals(scheme) || "https".equals(scheme)) || u.getHost() == null) {
                return null;
            }
            int port = u.getPort();
            boolean defaultPort = port == -1 || ("http".equals(scheme) && port == 80)
                    || ("https".equals(scheme) && port == 443);
            return scheme + "://" + u.getHost().toLowerCase(Locale.ROOT) + (defaultPort ? "" : ":" + port);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static ApiException forbidden() {
        return new ApiException(HttpStatus.FORBIDDEN, "CSRF_CHECK_FAILED", "This request must come from the CodeSentinel app.");
    }
}
