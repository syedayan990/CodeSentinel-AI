package in.CodeSentinel.CodeSentinel_AI.auth;

import in.CodeSentinel.CodeSentinel_AI.user.User;
import in.CodeSentinel.CodeSentinel_AI.user.UserRepository;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * POST /api/auth/exchange behind the real SecurityConfig: the hand-off cookie (not a bearer token) is the
 * credential, the JWT comes back only in the body with no-store, and the cookie is cleared on every answer.
 * Redis, the user table and JWT signing are mocked; nothing leaves the JVM.
 */
@WebMvcTest(AuthExchangeController.class)
@Import({SecurityConfig.class, JwtConfig.class, AuthExchangeControllerSecurityTest.JwtPropsConfig.class})
@TestPropertySource(properties = {
        "app.jwt.secret=unit-test-only-hs256-secret-not-real-0123456789",
        "app.jwt.issuer=codesentinel-test",
        "app.jwt.expiry=PT15M",
        "app.frontend.base-url=http://localhost:5173"
})
class AuthExchangeControllerSecurityTest {

    @TestConfiguration
    @EnableConfigurationProperties(JwtProperties.class)
    static class JwtPropsConfig {
    }

    private static final String CODE = "A".repeat(43);

    @Autowired private MockMvc mvc;

    @MockitoBean private LoginHandoffStore handoffs;
    @MockitoBean private UserRepository users;
    @MockitoBean private JwtService jwtService;
    /** Phase K: the exchange now starts a sign-in session (access JWT + HttpOnly refresh cookie). */
    @MockitoBean private AuthSessionService sessions;
    @MockitoBean private ClientRegistrationRepository clientRegistrationRepository;
    @MockitoBean private OAuth2LoginSuccessHandler oAuth2LoginSuccessHandler;

    private static void assertCookieCleared(MvcResult result) {
        String setCookie = result.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(setCookie)
                .startsWith(LoginRedirects.COOKIE + "=;")
                .contains("Max-Age=0", "Path=/api/auth", "HttpOnly", "SameSite=Strict");
    }

    @Test
    void aValidHandoffIsExchangedForAJwtInTheBodyOnly() throws Exception {
        User user = mock(User.class);
        when(handoffs.consume(CODE)).thenReturn(Optional.of(42L));
        when(users.findById(42L)).thenReturn(Optional.of(user));
        when(sessions.start(user)).thenReturn(new AuthSessionService.Session(
                new JwtService.IssuedToken("header.payload.sig", "Bearer", 900), "R".repeat(43), java.time.Duration.ofDays(7)));

        MvcResult result = mvc.perform(post("/api/auth/exchange")
                        .header(AuthExchangeController.HEADER, "1")
                        .cookie(new Cookie(LoginRedirects.COOKIE, CODE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").value("header.payload.sig"))
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.expiresIn").value(900))
                .andReturn();

        assertThat(result.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).contains("no-store");
        assertThat(result.getResponse().getHeader(HttpHeaders.LOCATION)).isNull();
        assertCookieCleared(result);
        // Phase K: the refresh token is only in the HttpOnly cookie, never in the body
        assertThat(result.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).anySatisfy(c -> assertThat(c)
                .startsWith(RefreshCookies.COOKIE + "=" + "R".repeat(43))
                .contains("HttpOnly", "SameSite=Strict", "Path=/api/auth", "Max-Age=604800", "Secure"));
        assertThat(result.getResponse().getContentAsString()).doesNotContain("R".repeat(43));
    }

    @Test
    void anUnknownExpiredOrReusedCodeIs401AndNoJwtIsIssued() throws Exception {
        when(handoffs.consume(CODE)).thenReturn(Optional.empty());

        MvcResult result = mvc.perform(post("/api/auth/exchange")
                        .header(AuthExchangeController.HEADER, "1")
                        .cookie(new Cookie(LoginRedirects.COOKIE, CODE)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("LOGIN_HANDOFF_INVALID"))
                .andReturn();

        assertCookieCleared(result);
        verify(sessions, never()).start(any());
    }

    @Test
    void noCookieIs401() throws Exception {
        when(handoffs.consume(null)).thenReturn(Optional.empty());
        mvc.perform(post("/api/auth/exchange").header(AuthExchangeController.HEADER, "1"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("LOGIN_HANDOFF_INVALID"));
        verify(sessions, never()).start(any());
    }

    @Test
    void withoutTheAppHeaderTheCodeIsNotEvenLookedAt() throws Exception {
        mvc.perform(post("/api/auth/exchange").cookie(new Cookie(LoginRedirects.COOKIE, CODE)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("LOGIN_EXCHANGE_HEADER_REQUIRED"));
        verify(handoffs, never()).consume(any());
        verify(sessions, never()).start(any());
    }

    @Test
    void onlyPostIsPublicOtherApiRoutesStillNeedABearerToken() throws Exception {
        mvc.perform(get("/api/auth/exchange")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/me")).andExpect(status().isUnauthorized());
        verify(handoffs, never()).consume(any());
    }
}
