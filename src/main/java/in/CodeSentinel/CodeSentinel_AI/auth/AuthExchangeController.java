package in.CodeSentinel.CodeSentinel_AI.auth;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.user.User;
import in.CodeSentinel.CodeSentinel_AI.user.UserRepository;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * POST /api/auth/exchange: redeems the single-use hand-off cookie set by {@link OAuth2LoginSuccessHandler} for a
 * CodeSentinel JWT, returned only in this response body (never in a URL or a cookie). The frontend keeps it in
 * memory.
 *
 * <ul>
 *   <li>The cookie is HttpOnly + SameSite=Strict, so script can't read it and other sites can't make the browser
 *       send it.</li>
 *   <li>The custom {@value #HEADER} header makes any cross-origin call a CORS preflight, which this backend (no
 *       CORS configuration) refuses, so another site can't use this endpoint even if a cookie were sent.</li>
 *   <li>The code is spent on first use and expires after {@code app.auth.handoff-ttl}; the cookie is cleared on
 *       every answer.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/auth")
public class AuthExchangeController {

    static final String HEADER = "X-CodeSentinel-Login";

    private final LoginHandoffStore handoffs;
    private final UserRepository users;
    private final JwtService jwtService;
    private final LoginRedirects redirects;
    /** Phase K: the sign-in session (refresh cookie) started together with the access JWT. */
    private final AuthSessionService sessions;
    private final RefreshCookies refreshCookies;

    public AuthExchangeController(
            LoginHandoffStore handoffs,
            UserRepository users,
            JwtService jwtService,
            AuthSessionService sessions,
            @Value("${app.frontend.base-url}") String frontendBaseUrl,
            @Value("${app.auth.cookie-secure:true}") boolean secureCookie
    ) {
        this.handoffs = handoffs;
        this.users = users;
        this.jwtService = jwtService;
        this.sessions = sessions;
        this.redirects = new LoginRedirects(frontendBaseUrl, secureCookie);
        this.refreshCookies = new RefreshCookies(frontendBaseUrl, secureCookie);
    }

    @PostMapping("/exchange")
    public ResponseEntity<JwtService.IssuedToken> exchange(
            @CookieValue(name = LoginRedirects.COOKIE, required = false) String code,
            @RequestHeader(name = HEADER, required = false) String marker,
            HttpServletResponse response
    ) {
        // Whatever happens, the browser forgets the hand-off cookie.
        response.addHeader(HttpHeaders.SET_COOKIE, redirects.clearedCookie().toString());

        if (!"1".equals(marker)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "LOGIN_EXCHANGE_HEADER_REQUIRED",
                    "This request must come from the CodeSentinel app.");
        }

        Long userId = handoffs.consume(code).orElseThrow(() -> new ApiException(
                HttpStatus.UNAUTHORIZED, "LOGIN_HANDOFF_INVALID",
                "This sign-in link has expired or was already used. Continue with GitHub again."));

        User user = users.findById(userId).orElseThrow(() -> new ApiException(
                HttpStatus.UNAUTHORIZED, "LOGIN_HANDOFF_INVALID",
                "This sign-in link has expired or was already used. Continue with GitHub again."));

        // Phase K: the same hand-off now also starts a session: the refresh token goes ONLY into the HttpOnly cookie
        AuthSessionService.Session session = sessions.start(user);
        // added to the servlet response like the cleared hand-off cookie above, so both Set-Cookie headers are sent
        response.addHeader(HttpHeaders.SET_COOKIE,
                refreshCookies.cookie(session.refreshToken(), session.refreshMaxAge()).toString());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .body(session.access());
    }
}
