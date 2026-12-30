package io.github.syedayan990.codesentinel.rag.api;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import io.github.syedayan990.codesentinel.auth.JwtConfig;
import io.github.syedayan990.codesentinel.auth.JwtProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import io.github.syedayan990.codesentinel.auth.OAuth2LoginSuccessHandler;
import io.github.syedayan990.codesentinel.auth.SecurityConfig;
import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.common.RateLimitExceededException;
import io.github.syedayan990.codesentinel.rag.RagService;
import io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MVC slice with the real SecurityConfig + JwtConfig (unmodified), so the
 * /api/** bearer-token filter chain is exercised. No DataSource, Redis,
 * indexing worker, GitHub or OpenAI beans are created: RagService and the
 * OAuth2-login collaborators are mocks.
 *
 * The HS256 secret below is a throw-away test value, not a real credential;
 * tokens are minted locally and never leave the JVM.
 */
@WebMvcTest(ChatController.class)
@Import({SecurityConfig.class, JwtConfig.class, ChatControllerSecurityTest.JwtPropsConfig.class})
@TestPropertySource(properties = {
        "app.jwt.secret=unit-test-only-hs256-secret-not-real-0123456789",
        "app.jwt.issuer=codesentinel-test",
        "app.jwt.expiry=PT15M"
})
class ChatControllerSecurityTest {

    @TestConfiguration
    @EnableConfigurationProperties(JwtProperties.class)
    static class JwtPropsConfig {
    }

    private static final String BODY = "{\"repoId\":1,\"question\":\"How are refunds handled?\"}";

    @Autowired private MockMvc mvc;
    @Autowired private JwtEncoder jwtEncoder;

    @MockitoBean private RagService ragService;
    @MockitoBean private ChatRateLimiter rateLimiter;
    @MockitoBean private ClientRegistrationRepository clientRegistrationRepository;
    @MockitoBean private OAuth2LoginSuccessHandler oAuth2LoginSuccessHandler;

    private static String mint(JwtEncoder encoder, String subject, String issuer, Instant exp) {
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .subject(subject)
                .issuer(issuer) // Aud is required
                .audience(java.util.List.of("codesentinel-api"))
                .issuedAt(exp.minusSeconds(900))
                .expiresAt(exp)
                .claim("roles", List.of("USER"))
                .build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }

    private String validToken(String subject) {
        return mint(jwtEncoder, subject, "codesentinel-test", Instant.now().plusSeconds(600));
    }

    private static MockHttpServletRequestBuilder chat(String body) {
        return post("/api/chat").contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private ResultActions perform(MockHttpServletRequestBuilder req) throws Exception {
        return mvc.perform(req);
    }

    private static ChatAnswer answer() {
        return new ChatAnswer("ok", true, false, List.of(), true, null, null,
                new RetrievalStats(1, 1, 1, 0.1), 1);
    }

    @Test
    void validlySignedTokenWithNonNumericOrNonPositiveSubjectIs401NotA500() throws Exception {
        for (String subject : List.of("not-a-number", "0", "-5", "9223372036854775808")) {
            perform(chat(BODY).header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken(subject)))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("INVALID_TOKEN"))
                    .andExpect(content().string(not(containsString(subject.equals("0") ? "\"0\"" : subject))));
        }
        verifyNoInteractions(ragService, rateLimiter);
    }

    @Test
    void noTokenIs401AndServiceNotCalled() throws Exception {
        perform(chat(BODY)).andExpect(status().isUnauthorized());
        verifyNoInteractions(ragService);
    }

    @Test
    void garbageTokenIs401() throws Exception {
        perform(chat(BODY).header(HttpHeaders.AUTHORIZATION, "Bearer not.a.jwt"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(ragService);
    }

    @Test
    void tokenSignedWithAnotherKeyIs401() throws Exception {
        JwtEncoder attacker = new NimbusJwtEncoder(new ImmutableSecret<>(new SecretKeySpec(
                "attacker-controlled-secret-0123456789abcdef".getBytes(StandardCharsets.UTF_8), "HmacSHA256")));
        String forged = mint(attacker, "1", "codesentinel-test", Instant.now().plusSeconds(600));

        perform(chat(BODY).header(HttpHeaders.AUTHORIZATION, "Bearer " + forged))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(ragService);
    }

    @Test
    void expiredTokenIs401() throws Exception {
        String expired = mint(jwtEncoder, "42", "codesentinel-test", Instant.now().minusSeconds(120));

        perform(chat(BODY).header(HttpHeaders.AUTHORIZATION, "Bearer " + expired))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(ragService);
    }

    @Test
    void wrongIssuerIs401() throws Exception {
        String other = mint(jwtEncoder, "42", "someone-else", Instant.now().plusSeconds(600));

        perform(chat(BODY).header(HttpHeaders.AUTHORIZATION, "Bearer " + other))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(ragService);
    }

    @Test
    void validTokenIs200AndUserIdComesFromJwtSubject() throws Exception {
        when(ragService.ask(42L, 1L, "How are refunds handled?", List.of())).thenReturn(answer());

        perform(chat(BODY).header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken("42")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.grounded").value(false));

        verify(ragService).ask(42L, 1L, "How are refunds handled?", List.of());
    }

    @Test
    void userIdInRequestBodyCannotOverrideAuthenticatedIdentity() throws Exception {
        when(ragService.ask(anyLong(), anyLong(), anyString(), anyList())).thenReturn(answer());

        perform(chat("{\"repoId\":1,\"question\":\"How are refunds handled?\",\"userId\":999}")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken("42")))
                .andExpect(status().isOk());

        verify(ragService).ask(42L, 1L, "How are refunds handled?", List.of());
    }

    @Test
    void validationRunsBehindAuthentication() throws Exception {
        perform(chat("{\"repoId\":1,\"question\":\"ab\"}")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken("42")))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(content().string(not(containsString("\"ab\""))));
        perform(chat("{bad json").header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken("42")))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(ragService);
    }

    /**
     * KNOWN ISSUE (reported, not fixed): with spring.mvc.problemdetails.enabled=true,
     * Boot's ProblemDetailsExceptionHandler takes precedence over GlobalExceptionHandler
     * for MethodArgumentNotValidException / HttpMessageNotReadableException, so the
     * running app returns a generic ProblemDetail without "code"/"errors".
     * This test pins the current behaviour; it will fail once precedence is fixed,
     * at which point it should be replaced by $.code == VALIDATION_ERROR assertions.
     */
    @Test
    void knownIssue_bootProblemDetailsHandlerShadowsGlobalValidationHandler() throws Exception {
        perform(chat("{\"repoId\":1,\"question\":\"ab\"}")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken("42")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").doesNotExist())
                .andExpect(jsonPath("$.errors").doesNotExist())
                .andExpect(jsonPath("$.detail").value("Invalid request content."));

        perform(chat("{bad json").header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken("42")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").doesNotExist());
    }

    @Test
    void foreignRepoSurfacesAs404ThroughFullChain() throws Exception {
        when(ragService.ask(any(), any(), any(), any())).thenThrow(
                new ApiException(HttpStatus.NOT_FOUND, "REPO_NOT_FOUND", "Repository not found."));

        perform(chat(BODY).header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken("42")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("REPO_NOT_FOUND"));
    }

    @Test
    void getOnChatEndpointIsNotAllowedEvenWhenAuthenticated() throws Exception {
        perform(get("/api/chat").header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken("42")))
                .andExpect(status().isMethodNotAllowed());
        verifyNoInteractions(ragService);
    }

    // ---- per-user rate limiting -------------------------------------------------

    @Test
    void rateLimitedRequestIs429WithSafeBodyAndRetryAfterAndServiceNotCalled() throws Exception {
        doThrow(new RateLimitExceededException(17)).when(rateLimiter).acquire(987654321L);

        perform(chat(BODY).header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken("987654321")))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "17"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.retryAfterSeconds").value(17))
                .andExpect(jsonPath("$.detail").value("Too many requests. Please wait before trying again."))
                .andExpect(jsonPath("$.answer").doesNotExist())
                .andExpect(jsonPath("$.citations").doesNotExist())
                .andExpect(jsonPath("$.userId").doesNotExist())
                .andExpect(content().string(not(containsString("987654321"))));

        verifyNoInteractions(ragService);
    }

    @Test
    void rateLimitIsKeyedByJwtSubjectNotByUserIdInBody() throws Exception {
        when(ragService.ask(anyLong(), any(), anyString(), anyList())).thenReturn(answer());
        String spoofed = "{\"repoId\":1,\"userId\":7,\"question\":\"How are refunds handled?\"}";

        perform(chat(spoofed).header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken("42")))
                .andExpect(status().isOk());

        verify(rateLimiter).acquire(42L);
        verify(rateLimiter, never()).acquire(7L);
    }

    @Test
    void unauthenticatedRequestNeverReachesTheRateLimiter() throws Exception {
        perform(chat(BODY)).andExpect(status().isUnauthorized());
        verifyNoInteractions(rateLimiter);
    }
}
