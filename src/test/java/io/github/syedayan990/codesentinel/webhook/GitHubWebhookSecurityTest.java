package io.github.syedayan990.codesentinel.webhook;

import io.github.syedayan990.codesentinel.api.MeController;
import io.github.syedayan990.codesentinel.api.PingController;
import io.github.syedayan990.codesentinel.auth.JwtConfig;
import io.github.syedayan990.codesentinel.auth.JwtProperties;
import io.github.syedayan990.codesentinel.auth.OAuth2LoginSuccessHandler;
import io.github.syedayan990.codesentinel.auth.SecurityConfig;
import io.github.syedayan990.codesentinel.user.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The real, unmodified SecurityConfig + JwtConfig in an MVC slice, following
 * {@code ChatControllerSecurityTest}. Only {@code POST /api/webhooks/github} may skip the JWT; everything else under
 * /api/** stays behind the bearer-token chain.
 * <p>
 * The service, user repository and OAuth2-login collaborators are mocks: no DataSource, Redis, GitHub or OpenAI.
 * The HS256 JWT secret and the webhook secret are throw-away test values, not real credentials.
 */
@WebMvcTest(controllers = {GitHubWebhookController.class, MeController.class, PingController.class})
@Import({SecurityConfig.class, JwtConfig.class, GitHubWebhookSecurityTest.PropsConfig.class})
@TestPropertySource(properties = {
        "app.jwt.secret=unit-test-only-hs256-secret-not-real-0123456789",
        "app.jwt.issuer=codesentinel-test",
        "app.jwt.expiry=PT15M",
        "app.webhook.secret=" + GitHubWebhookSecurityTest.WEBHOOK_SECRET
})
class GitHubWebhookSecurityTest {

    static final String WEBHOOK_SECRET = "unit-test-webhook-secret-0123456789";

    @TestConfiguration
    @EnableConfigurationProperties({JwtProperties.class, WebhookProperties.class})
    static class PropsConfig {
    }

    private static final byte[] BODY = "{\"zen\":\"z\",\"hook_id\":1}".getBytes(StandardCharsets.UTF_8);
    private static final String BEARER_CHALLENGE = "Bearer";

    @Autowired private MockMvc mvc;
    @Autowired private JwtEncoder jwtEncoder;

    @MockitoBean private GitHubWebhookService service;
    @MockitoBean private UserRepository userRepository;
    @MockitoBean private ClientRegistrationRepository clientRegistrationRepository;
    @MockitoBean private OAuth2LoginSuccessHandler oAuth2LoginSuccessHandler;

    private String validToken() {
        Instant exp = Instant.now().plusSeconds(600);
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .subject("7")
                .issuer("codesentinel-test") // Aud is required
                .audience(java.util.List.of("codesentinel-api"))
                .issuedAt(exp.minusSeconds(900))
                .expiresAt(exp)
                .claim("roles", List.of("USER"))
                .build();
        return jwtEncoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }

    private static MockHttpServletRequestBuilder signedPing(MockHttpServletRequestBuilder req) {
        return req.contentType(MediaType.APPLICATION_JSON)
                .header("X-GitHub-Event", "ping")
                .header("X-GitHub-Delivery", "d-1")
                .header("X-Hub-Signature-256", WebhookSignature.sign(WEBHOOK_SECRET, BODY))
                .content(BODY);
    }

    // ------------------------------------------------------------------ the one open route

    @Test
    void aSignedPostReachesTheWebhookControllerWithoutAJwt() throws Exception {
        when(service.handle(eq("d-1"), eq("ping"), any()))
                .thenReturn(GitHubWebhookService.Result.ignored("ping"));

        mvc.perform(signedPing(post("/api/webhooks/github")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ignored"))
                .andExpect(jsonPath("$.reason").value("ping"));

        verify(service).handle(eq("d-1"), eq("ping"), eq(BODY));
    }

    @Test
    void withoutAJwtAnUnsignedPostIsRejectedByTheControllerNotByTheJwtChain() throws Exception {
        // The 401 carries the controller's code and no Bearer challenge: the request got past security.
        mvc.perform(post("/api/webhooks/github").contentType(MediaType.APPLICATION_JSON)
                        .header("X-GitHub-Event", "ping").header("X-GitHub-Delivery", "d-1").content(BODY))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_SIGNATURE"))
                .andExpect(header().doesNotExist(HttpHeaders.WWW_AUTHENTICATE));

        verifyNoInteractions(service);
    }

    @Test
    void csrfIsNotRequiredForTheWebhook() throws Exception {
        when(service.handle(any(), any(), any())).thenReturn(GitHubWebhookService.Result.ignored("ping"));

        // No CSRF token, no session, no cookie: exactly what GitHub sends.
        mvc.perform(signedPing(post("/api/webhooks/github"))).andExpect(status().isOk());
    }

    // ------------------------------------------------------------------ everything else stays protected

    @Test
    void otherMethodsOnTheWebhookPathStillNeedAJwt() throws Exception {
        for (MockHttpServletRequestBuilder req : List.of(
                get("/api/webhooks/github"),
                put("/api/webhooks/github"),
                delete("/api/webhooks/github"))) {
            mvc.perform(signedPing(req))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, startsWith(BEARER_CHALLENGE)));
        }
        verifyNoInteractions(service);
    }

    @Test
    void otherPathsUnderWebhooksStillNeedAJwt() throws Exception {
        for (String path : List.of("/api/webhooks", "/api/webhooks/gitlab", "/api/webhooks/github/extra",
                "/api/webhooks/github/", "/api/webhooks/GITHUB")) {
            mvc.perform(signedPing(post(path)))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, startsWith(BEARER_CHALLENGE)));
        }
        verifyNoInteractions(service);
    }

    @Test
    void otherProtectedApiRoutesStillNeedAJwt() throws Exception {
        mvc.perform(get("/api/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, startsWith(BEARER_CHALLENGE)));
        // Not a controller in this slice: the chain refuses it before any dispatch.
        mvc.perform(post("/api/repos/1/index"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(userRepository);
    }

    @Test
    void aValidJwtStillOpensProtectedRoutes() throws Exception {
        when(userRepository.findById(anyLong())).thenReturn(Optional.empty());

        // 404 from the controller (no such user in the mock) proves authentication passed.
        mvc.perform(get("/api/me").header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken()))
                .andExpect(status().is(HttpStatus.NOT_FOUND.value()));
        verify(userRepository).findById(7L);
    }

    @Test
    void anAuthenticatedGetOnTheWebhookPathIsStillNotAWebhook() throws Exception {
        // Authentication passes, but only POST is mapped.
        mvc.perform(get("/api/webhooks/github").header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken()))
                .andExpect(status().isMethodNotAllowed());
        verifyNoInteractions(service);
    }

    @Test
    void pingStaysPublic() throws Exception {
        mvc.perform(get("/api/ping")).andExpect(status().isOk());
    }
}
