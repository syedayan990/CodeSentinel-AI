package in.CodeSentinel.CodeSentinel_AI.auth;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase K1: /api/auth/refresh, /logout, /logout-all behind the real SecurityConfig and JwtConfig. The session service
 * is mocked; nothing touches a database or Redis.
 */
@WebMvcTest(AuthSessionController.class)
@Import({SecurityConfig.class, JwtConfig.class, AuthSessionControllerSecurityTest.JwtPropsConfig.class})
@TestPropertySource(properties = {
        "app.jwt.secret=unit-test-only-hs256-secret-not-real-0123456789",
        "app.jwt.issuer=codesentinel-test",
        "app.jwt.expiry=PT15M",
        "app.frontend.base-url=http://localhost:5173",
        "app.auth.cookie-secure=true"
})
class AuthSessionControllerSecurityTest {

    @TestConfiguration
    @EnableConfigurationProperties(JwtProperties.class)
    static class JwtPropsConfig {
    }

    private static final String ORIGIN = "http://localhost:5173";
    private static final String OLD = "O".repeat(43);
    private static final String NEW = "N".repeat(43);

    @Autowired private MockMvc mvc;
    @Autowired private JwtEncoder encoder;

    @MockitoBean private AuthSessionService sessions;
    @MockitoBean private ClientRegistrationRepository clientRegistrationRepository;
    @MockitoBean private OAuth2LoginSuccessHandler oAuth2LoginSuccessHandler;

    private static AuthSessionService.Session rotated() {
        return new AuthSessionService.Session(new JwtService.IssuedToken("a.b.c", "Bearer", 900), NEW, Duration.ofDays(7));
    }

    private String bearer(String audience, String issuer) {
        Instant now = Instant.now();
        JwtClaimsSet.Builder b = JwtClaimsSet.builder().subject("7").issuedAt(now).expiresAt(now.plusSeconds(600))
                .claim("roles", List.of("USER"));
        if (issuer != null) {
            b.issuer(issuer);
        }
        if (audience != null) {
            b.audience(List.of(audience));
        }
        return "Bearer " + encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), b.build()))
                .getTokenValue();
    }

    @Test
    void refreshRotatesTheCookieWithStrictAttributesAndReturnsOnlyTheAccessTokenInTheBody() throws Exception {
        when(sessions.refresh(OLD)).thenReturn(rotated());

        MvcResult r = mvc.perform(post("/api/auth/refresh").header(RefreshCookies.HEADER, "1").header("Origin", ORIGIN)
                        .cookie(new Cookie(RefreshCookies.COOKIE, OLD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").value("a.b.c"))
                .andReturn();

        String cookie = r.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(cookie).startsWith(RefreshCookies.COOKIE + "=" + NEW + ";")
                .contains("Path=/api/auth", "Max-Age=604800", "Secure", "HttpOnly", "SameSite=Strict");
        assertThat(r.getResponse().getContentAsString()).doesNotContain(NEW).doesNotContain(OLD);
        assertThat(r.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).contains("no-store");
    }

    @Test
    void aGraceRefreshReturnsAnAccessTokenAndLeavesTheCookieAlone() throws Exception {
        when(sessions.refresh(OLD)).thenReturn(new AuthSessionService.Session(
                new JwtService.IssuedToken("a.b.c", "Bearer", 900), null, null));
        MvcResult r = mvc.perform(post("/api/auth/refresh").header(RefreshCookies.HEADER, "1").header("Origin", ORIGIN)
                        .cookie(new Cookie(RefreshCookies.COOKIE, OLD)))
                .andExpect(status().isOk()).andReturn();
        assertThat(r.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
    }

    @Test
    void anInvalidRefreshIs401AndClearsTheCookie() throws Exception {
        when(sessions.refresh(OLD)).thenThrow(AuthSessionService.invalid());
        MvcResult r = mvc.perform(post("/api/auth/refresh").header(RefreshCookies.HEADER, "1").header("Origin", ORIGIN)
                        .cookie(new Cookie(RefreshCookies.COOKIE, OLD)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("REFRESH_INVALID"))
                .andReturn();
        assertThat(r.getResponse().getHeader(HttpHeaders.SET_COOKIE))
                .startsWith(RefreshCookies.COOKIE + "=;").contains("Max-Age=0", "Path=/api/auth");
    }

    @Test
    void withoutTheHeaderOrFromAnotherOriginItIs403AndTheTokenIsNotEvenLookedAt() throws Exception {
        mvc.perform(post("/api/auth/refresh").header("Origin", ORIGIN).cookie(new Cookie(RefreshCookies.COOKIE, OLD)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_CHECK_FAILED"));
        mvc.perform(post("/api/auth/refresh").header(RefreshCookies.HEADER, "1").header("Origin", "https://evil.example")
                        .cookie(new Cookie(RefreshCookies.COOKIE, OLD)))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/auth/refresh").header(RefreshCookies.HEADER, "1")
                        .cookie(new Cookie(RefreshCookies.COOKIE, OLD)))
                .andExpect(status().isForbidden());                         // neither Origin nor Referer
        mvc.perform(post("/api/auth/logout").header(RefreshCookies.HEADER, "1").header("Origin", "http://localhost:5174")
                        .cookie(new Cookie(RefreshCookies.COOKIE, OLD)))
                .andExpect(status().isForbidden());
        verify(sessions, never()).refresh(any());
        verify(sessions, never()).logout(any());
    }

    @Test
    void aSameOriginRefererIsAcceptedWhenOriginIsMissing() throws Exception {
        when(sessions.refresh(OLD)).thenReturn(rotated());
        mvc.perform(post("/api/auth/refresh").header(RefreshCookies.HEADER, "1")
                        .header("Referer", ORIGIN + "/#/chat").cookie(new Cookie(RefreshCookies.COOKIE, OLD)))
                .andExpect(status().isOk());
    }

    @Test
    void logoutRevokesClearsTheCookieAndIs204EvenWithoutACookie() throws Exception {
        MvcResult r = mvc.perform(post("/api/auth/logout").header(RefreshCookies.HEADER, "1").header("Origin", ORIGIN)
                        .cookie(new Cookie(RefreshCookies.COOKIE, OLD)))
                .andExpect(status().isNoContent()).andReturn();
        verify(sessions).logout(OLD);
        assertThat(r.getResponse().getHeader(HttpHeaders.SET_COOKIE))
                .startsWith(RefreshCookies.COOKIE + "=;").contains("Max-Age=0", "Path=/api/auth", "HttpOnly",
                        "SameSite=Strict", "Secure");

        mvc.perform(post("/api/auth/logout").header(RefreshCookies.HEADER, "1").header("Origin", ORIGIN))
                .andExpect(status().isNoContent());
    }

    @Test
    void logoutAllNeedsAValidAccessTokenWithIssAndAud() throws Exception {
        mvc.perform(post("/api/auth/logout-all")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/logout-all").header(HttpHeaders.AUTHORIZATION, bearer(null, "codesentinel-test")))
                .andExpect(status().isUnauthorized());                     // no aud
        mvc.perform(post("/api/auth/logout-all")
                        .header(HttpHeaders.AUTHORIZATION, bearer("someone-else", "codesentinel-test")))
                .andExpect(status().isUnauthorized());                     // wrong aud
        mvc.perform(post("/api/auth/logout-all").header(HttpHeaders.AUTHORIZATION, bearer("codesentinel-api", null)))
                .andExpect(status().isUnauthorized());                     // no iss
        mvc.perform(post("/api/auth/logout-all")
                        .header(HttpHeaders.AUTHORIZATION, bearer("codesentinel-api", "another-issuer")))
                .andExpect(status().isUnauthorized());                     // wrong iss
        verify(sessions, never()).logoutAll(org.mockito.ArgumentMatchers.anyLong());

        MvcResult r = mvc.perform(post("/api/auth/logout-all")
                        .header(HttpHeaders.AUTHORIZATION, bearer("codesentinel-api", "codesentinel-test")))
                .andExpect(status().isNoContent()).andReturn();
        verify(sessions).logoutAll(7L);
        assertThat(r.getResponse().getHeader(HttpHeaders.SET_COOKIE)).contains("Max-Age=0");
    }

    @Test
    void theOriginRuleNormalisesDefaultPortsAndCase() {
        assertThat(RefreshCookies.origin("HTTPS://App.Example.com:443/x")).isEqualTo("https://app.example.com");
        assertThat(RefreshCookies.origin("http://localhost:5173/#/login")).isEqualTo("http://localhost:5173");
        assertThat(RefreshCookies.origin("javascript:alert(1)")).isNull();
        assertThat(new ApiException(HttpStatus.FORBIDDEN, "x", "y").getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
    }
}
