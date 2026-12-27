package in.CodeSentinel.CodeSentinel_AI.auth;

import in.CodeSentinel.CodeSentinel_AI.user.User;
import in.CodeSentinel.CodeSentinel_AI.user.UserService;
import in.CodeSentinel.CodeSentinel_AI.vault.TokenVault;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * Finishes GitHub sign-in.
 *
 * <ol>
 *   <li>Creates or updates the CodeSentinel user from the GitHub profile.</li>
 *   <li>Encrypts and stores the GitHub access token in the {@link TokenVault} (it never reaches the browser).</li>
 *   <li>Drops the OAuth session (the API itself stays stateless).</li>
 *   <li>Issues a single-use hand-off code ({@link LoginHandoffStore}) in an HttpOnly, SameSite=Strict cookie and
 *       redirects to the frontend's {@code #/auth/callback}. The frontend exchanges it for the CodeSentinel JWT with
 *       {@code POST /api/auth/exchange} and keeps that JWT in memory only.</li>
 * </ol>
 *
 * Neither token is ever written to a URL, a response body of this redirect, or a log. Any failure sends the browser
 * to the sign-in page with a fixed error code instead of an error page.
 */
@Component
public class OAuth2LoginSuccessHandler
        implements AuthenticationSuccessHandler {

    private static final Logger log = LoggerFactory.getLogger(OAuth2LoginSuccessHandler.class);

    private final UserService userService;
    private final TokenVault tokenVault;
    private final OAuth2AuthorizedClientRepository authorizedClients;
    private final LoginHandoffStore handoffs;
    private final LoginRedirects redirects;

    public OAuth2LoginSuccessHandler(
            UserService userService,
            TokenVault tokenVault,
            OAuth2AuthorizedClientRepository authorizedClients,
            LoginHandoffStore handoffs,
            @Value("${app.frontend.base-url:http://localhost:5173}") String frontendBaseUrl,
            @Value("${app.auth.cookie-secure:false}") boolean secureCookie
    ) {
        this.userService = userService;
        this.tokenVault = tokenVault;
        this.authorizedClients = authorizedClients;
        this.handoffs = handoffs;
        this.redirects = new LoginRedirects(frontendBaseUrl, secureCookie);
    }

    @Override
    public void onAuthenticationSuccess(
            HttpServletRequest request,
            HttpServletResponse response,
            Authentication authentication
    ) throws IOException {

        String code;
        try {
            code = completeLogin(request, response, authentication);
        } catch (RuntimeException e) {
            // Exception type only: messages could carry provider details.
            log.warn("GitHub sign-in could not be completed errorType={}", e.getClass().getSimpleName());
            endOAuthSession(request);
            noStore(response);
            response.sendRedirect(redirects.errorUrl(LoginRedirects.ERROR_FAILED));
            return;
        }

        endOAuthSession(request);
        noStore(response);
        response.addHeader(HttpHeaders.SET_COOKIE, redirects.handoffCookie(code, handoffs.ttl()).toString());
        response.sendRedirect(redirects.callbackUrl());
    }

    /** Upserts the user, vaults the GitHub token and returns a fresh hand-off code. */
    private String completeLogin(
            HttpServletRequest request,
            HttpServletResponse response,
            Authentication authentication
    ) {
        if (!(authentication instanceof OAuth2AuthenticationToken oauth)) {
            throw new IllegalStateException("Invalid OAuth2 authentication");
        }

        String registrationId = oauth.getAuthorizedClientRegistrationId();
        if (!TokenVault.GITHUB.equals(registrationId)) {
            throw new IllegalStateException("Unsupported OAuth provider");
        }

        OAuth2User githubUser = oauth.getPrincipal();
        User user = userService.upsertFromGitHub(githubUser);

        OAuth2AuthorizedClient client = authorizedClients.loadAuthorizedClient(registrationId, authentication, request);
        if (client == null) {
            throw new IllegalStateException("GitHub authorized client not found");
        }

        OAuth2AccessToken accessToken = client.getAccessToken();
        if (accessToken == null || accessToken.getTokenValue() == null || accessToken.getTokenValue().isBlank()) {
            throw new IllegalStateException("GitHub access token is missing");
        }

        // The scopes GitHub actually granted (they decide whether private repositories can be listed).
        String scopes = String.join(" ", accessToken.getScopes());

        // AES-GCM encrypted at rest; the plaintext token never leaves the server.
        tokenVault.store(user.getId(), TokenVault.GITHUB, accessToken.getTokenValue(), scopes, accessToken.getExpiresAt());

        // The GitHub token is no longer needed in the OAuth session.
        authorizedClients.removeAuthorizedClient(registrationId, authentication, request, response);

        return handoffs.issue(user.getId());
    }

    private static void endOAuthSession(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
    }

    private static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader(HttpHeaders.PRAGMA, "no-cache");
    }
}
