
package in.CodeSentinel.CodeSentinel_AI.auth;

import in.CodeSentinel.CodeSentinel_AI.user.User;
import in.CodeSentinel.CodeSentinel_AI.user.UserService;
import in.CodeSentinel.CodeSentinel_AI.vault.TokenVault;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.springframework.http.MediaType;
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
import java.nio.charset.StandardCharsets;

@Component
public class OAuth2LoginSuccessHandler
        implements AuthenticationSuccessHandler {

    private final UserService userService;
    private final JwtService jwtService;
    private final TokenVault tokenVault;
    private final OAuth2AuthorizedClientRepository authorizedClients;

    public OAuth2LoginSuccessHandler(
            UserService userService,
            JwtService jwtService,
            TokenVault tokenVault,
            OAuth2AuthorizedClientRepository authorizedClients
    ) {
        this.userService = userService;
        this.jwtService = jwtService;
        this.tokenVault = tokenVault;
        this.authorizedClients = authorizedClients;
    }

    @Override
    public void onAuthenticationSuccess(
            HttpServletRequest request,
            HttpServletResponse response,
            Authentication authentication
    ) throws IOException {

        // 1. Validate authentication type
        if (!(authentication instanceof OAuth2AuthenticationToken oauth)) {
            throw new IllegalStateException(
                    "Invalid OAuth2 authentication"
            );
        }

        String registrationId =
                oauth.getAuthorizedClientRegistrationId();

        // 2. This handler currently supports GitHub only
        if (!TokenVault.GITHUB.equals(registrationId)) {
            throw new IllegalStateException(
                    "Unsupported OAuth provider"
            );
        }

        // 3. Extract GitHub user profile
        OAuth2User githubUser = oauth.getPrincipal();

        // 4. Create or update user in PostgreSQL
        User user = userService.upsertFromGitHub(githubUser);

        // 5. Load GitHub authorized client
        OAuth2AuthorizedClient client =
                authorizedClients.loadAuthorizedClient(
                        registrationId,
                        authentication,
                        request
                );

        if (client == null) {
            throw new IllegalStateException(
                    "GitHub authorized client not found"
            );
        }

        // 6. Extract GitHub access token
        OAuth2AccessToken accessToken = client.getAccessToken();

        if (accessToken == null
                || accessToken.getTokenValue() == null
                || accessToken.getTokenValue().isBlank()) {

            throw new IllegalStateException(
                    "GitHub access token is missing"
            );
        }

        // 7. Extract scopes
        String scopes = String.join(
                " ",
                accessToken.getScopes()
        );

        // 8. Encrypt and persist token using TokenVault
        tokenVault.store(
                user.getId(),
                TokenVault.GITHUB,
                accessToken.getTokenValue(),
                scopes,
                accessToken.getExpiresAt()
        );

        // 9. Issue application JWT
        // GitHub token is NOT used as application JWT
        JwtService.IssuedToken token = jwtService.issue(user);

        // 10. Remove GitHub authorized client from session storage
        authorizedClients.removeAuthorizedClient(
                registrationId,
                authentication,
                request,
                response
        );

        // 11. Invalidate OAuth session
        HttpSession session = request.getSession(false);

        if (session != null) {
            session.invalidate();
        }

        SecurityContextHolder.clearContext();

        // 12. Return application JWT to client
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(
                StandardCharsets.UTF_8.name()
        );

        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Pragma", "no-cache");

        response.getWriter().write(
                String.format(
                        "{\"accessToken\":\"%s\",\"tokenType\":\"%s\",\"expiresIn\":%d}",
                        token.accessToken(),
                        token.tokenType(),
                        token.expiresIn()
                )
        );

        response.getWriter().flush();
    }
}
