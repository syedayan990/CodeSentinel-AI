package in.CodeSentinel.CodeSentinel_AI.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Phase K session endpoints.
 *
 * <ul>
 *   <li>{@code POST /api/auth/refresh} (cookie + CSRF rules of {@link RefreshCookies}): 200 with a new access JWT in the
 *       body (as the login exchange), and a rotated refresh cookie; 401 {@code REFRESH_INVALID} (cookie cleared).</li>
 *   <li>{@code POST /api/auth/logout} (cookie + CSRF rules): revokes the session, clears the cookie, 204. Idempotent.
 *       </li>
 *   <li>{@code POST /api/auth/logout-all} (access JWT): revokes every session of the user and every access token
 *       issued so far, clears the cookie, 204.</li>
 * </ul>
 * The refresh token is only ever in the HttpOnly cookie: never in a body, a URL or a log.
 */
@RestController
@RequestMapping("/api/auth")
public class AuthSessionController {

    private final AuthSessionService sessions;
    private final RefreshCookies cookies;

    public AuthSessionController(
            AuthSessionService sessions,
            @Value("${app.frontend.base-url}") String frontendBaseUrl,
            @Value("${app.auth.cookie-secure:true}") boolean secureCookie
    ) {
        this.sessions = sessions;
        this.cookies = new RefreshCookies(frontendBaseUrl, secureCookie);
    }

    @PostMapping("/refresh")
    public ResponseEntity<JwtService.IssuedToken> refresh(
            @CookieValue(name = RefreshCookies.COOKIE, required = false) String token,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        cookies.requireSameOrigin(request);
        AuthSessionService.Session session;
        try {
            session = sessions.refresh(token);
        } catch (RuntimeException e) {
            response.addHeader(HttpHeaders.SET_COOKIE, cookies.cleared().toString());
            throw e;
        }
        ResponseEntity.BodyBuilder ok = ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache");
        if (session.refreshToken() != null) {
            response.addHeader(HttpHeaders.SET_COOKIE, cookies.cookie(session.refreshToken(), session.refreshMaxAge()).toString());
        }
        return ok.body(session.access());
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(
            @CookieValue(name = RefreshCookies.COOKIE, required = false) String token,
            HttpServletRequest request
    ) {
        cookies.requireSameOrigin(request);
        sessions.logout(token);
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, cookies.cleared().toString())
                .cacheControl(CacheControl.noStore())
                .build();
    }

    @PostMapping("/logout-all")
    public ResponseEntity<Void> logoutAll(@AuthenticationPrincipal Jwt jwt) {
        sessions.logoutAll(Long.parseLong(jwt.getSubject()));
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, cookies.cleared().toString())
                .cacheControl(CacheControl.noStore())
                .build();
    }
}
