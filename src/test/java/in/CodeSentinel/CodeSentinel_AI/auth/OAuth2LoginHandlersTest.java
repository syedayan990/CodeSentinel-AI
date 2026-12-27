package in.CodeSentinel.CodeSentinel_AI.auth;

import in.CodeSentinel.CodeSentinel_AI.user.User;
import in.CodeSentinel.CodeSentinel_AI.user.UserService;
import in.CodeSentinel.CodeSentinel_AI.vault.TokenVault;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * GitHub OAuth success/failure handlers with every collaborator mocked (no GitHub, no Redis, no database).
 * The token values below are fake fixtures.
 */
class OAuth2LoginHandlersTest {

    private static final String FRONTEND = "http://localhost:5173";
    private static final String GITHUB_TOKEN = "gho_fake_unit_test_token";
    private static final String CODE = "B".repeat(43);

    private UserService userService;
    private TokenVault tokenVault;
    private OAuth2AuthorizedClientRepository clients;
    private LoginHandoffStore handoffs;
    private OAuth2LoginSuccessHandler success;
    private MockHttpServletRequest request;
    private MockHttpServletResponse response;
    private MockHttpSession session;

    @BeforeEach
    void setUp() {
        userService = mock(UserService.class);
        tokenVault = mock(TokenVault.class);
        clients = mock(OAuth2AuthorizedClientRepository.class);
        handoffs = mock(LoginHandoffStore.class);
        when(handoffs.ttl()).thenReturn(Duration.ofSeconds(60));
        success = new OAuth2LoginSuccessHandler(userService, tokenVault, clients, handoffs, FRONTEND, false);
        request = new MockHttpServletRequest();
        session = new MockHttpSession();
        request.setSession(session);
        response = new MockHttpServletResponse();
    }

    private static ClientRegistration github() {
        return ClientRegistration.withRegistrationId("github")
                .clientId("client-id-fixture")
                .clientSecret("client-secret-fixture")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                .authorizationUri("https://github.example/login/oauth/authorize")
                .tokenUri("https://github.example/login/oauth/access_token")
                .userInfoUri("https://api.github.example/user")
                .userNameAttributeName("id")
                .build();
    }

    private static OAuth2AuthenticationToken auth(String registrationId) {
        OAuth2User principal = new DefaultOAuth2User(AuthorityUtils.createAuthorityList("ROLE_USER"),
                Map.of("id", 99, "login", "octocat"), "id");
        return new OAuth2AuthenticationToken(principal, principal.getAuthorities(), registrationId);
    }

    @Test
    void successVaultsTheGitHubTokenSetsAnHttpOnlyHandoffCookieAndRedirectsWithoutAnyToken() throws Exception {
        OAuth2AuthenticationToken authentication = auth("github");
        User user = mock(User.class);
        when(user.getId()).thenReturn(42L);
        when(userService.upsertFromGitHub(any())).thenReturn(user);
        OAuth2AccessToken token = new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, GITHUB_TOKEN,
                Instant.now(), null, Set.of("read:user"));
        when(clients.loadAuthorizedClient(eq("github"), eq(authentication), any()))
                .thenReturn(new OAuth2AuthorizedClient(github(), "octocat", token));
        when(handoffs.issue(42L)).thenReturn(CODE);

        success.onAuthenticationSuccess(request, response, authentication);

        verify(tokenVault).store(42L, TokenVault.GITHUB, GITHUB_TOKEN, "read:user", null);
        verify(clients).removeAuthorizedClient(eq("github"), eq(authentication), any(), any());
        assertThat(response.getRedirectedUrl()).isEqualTo(FRONTEND + "/#/auth/callback");
        String setCookie = response.getHeader(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).startsWith(LoginRedirects.COOKIE + "=" + CODE + ";")
                .contains("HttpOnly", "SameSite=Strict", "Path=/api/auth", "Max-Age=60");
        // nothing secret anywhere else in the response
        assertThat(response.getRedirectedUrl()).doesNotContain(CODE).doesNotContain(GITHUB_TOKEN);
        assertThat(response.getContentAsString()).isEmpty();
        assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(session.isInvalid()).isTrue();
    }

    @Test
    void aMissingAuthorizedClientEndsOnTheSignInPageWithNoCookieAndNothingVaulted() throws Exception {
        OAuth2AuthenticationToken authentication = auth("github");
        User user = mock(User.class);
        when(user.getId()).thenReturn(42L);
        when(userService.upsertFromGitHub(any())).thenReturn(user);
        when(clients.loadAuthorizedClient(anyString(), any(), any())).thenReturn(null);

        success.onAuthenticationSuccess(request, response, authentication);

        assertThat(response.getRedirectedUrl()).isEqualTo(FRONTEND + "/#/login?error=github_login_failed");
        assertThat(response.getHeader(HttpHeaders.SET_COOKIE)).isNull();
        verify(tokenVault, never()).store(any(), any(), any(), any(), any());
        verify(handoffs, never()).issue(any());
        assertThat(session.isInvalid()).isTrue();
    }

    @Test
    void anotherProviderIsRefused() throws Exception {
        success.onAuthenticationSuccess(request, response, auth("google"));
        assertThat(response.getRedirectedUrl()).isEqualTo(FRONTEND + "/#/login?error=github_login_failed");
        verify(userService, never()).upsertFromGitHub(any());
        verify(handoffs, never()).issue(any());
    }

    @Test
    void cancellingOnGitHubSaysAccessDeniedOtherFailuresAreGeneric() throws Exception {
        OAuth2LoginFailureHandler failure = new OAuth2LoginFailureHandler(new LoginRedirects(FRONTEND, false));

        failure.onAuthenticationFailure(request, response,
                new OAuth2AuthenticationException(new OAuth2Error("access_denied", "The user denied <script>", null)));
        assertThat(response.getRedirectedUrl()).isEqualTo(FRONTEND + "/#/login?error=github_access_denied");

        MockHttpServletResponse second = new MockHttpServletResponse();
        failure.onAuthenticationFailure(new MockHttpServletRequest(), second,
                new OAuth2AuthenticationException(new OAuth2Error("invalid_state_parameter")));
        assertThat(second.getRedirectedUrl()).isEqualTo(FRONTEND + "/#/login?error=github_login_failed");

        MockHttpServletResponse third = new MockHttpServletResponse();
        failure.onAuthenticationFailure(new MockHttpServletRequest(), third, new BadCredentialsException("x"));
        assertThat(third.getRedirectedUrl()).isEqualTo(FRONTEND + "/#/login?error=github_login_failed");
    }
}
