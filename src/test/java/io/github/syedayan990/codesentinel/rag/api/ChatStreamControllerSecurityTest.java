package io.github.syedayan990.codesentinel.rag.api;

import io.github.syedayan990.codesentinel.auth.JwtConfig;
import io.github.syedayan990.codesentinel.auth.JwtProperties;
import io.github.syedayan990.codesentinel.auth.OAuth2LoginSuccessHandler;
import io.github.syedayan990.codesentinel.auth.SecurityConfig;
import io.github.syedayan990.codesentinel.common.RateLimitExceededException;
import io.github.syedayan990.codesentinel.rag.RagService;
import io.github.syedayan990.codesentinel.rag.RagStreamService;
import io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * POST /api/chat/stream behind the real SecurityConfig + JwtConfig filter chain.
 * The HS256 secret is a throw-away test value; tokens never leave the JVM.
 */
@WebMvcTest(ChatStreamController.class)
@Import({SecurityConfig.class, JwtConfig.class, ChatStreamControllerSecurityTest.JwtPropsConfig.class})
@TestPropertySource(properties = {
        "app.jwt.secret=unit-test-only-hs256-secret-not-real-0123456789",
        "app.jwt.issuer=codesentinel-test",
        "app.jwt.expiry=PT15M"
})
class ChatStreamControllerSecurityTest {

    @TestConfiguration
    @EnableConfigurationProperties(JwtProperties.class)
    static class JwtPropsConfig {
    }

    private static final String BODY = "{\"repoId\":1,\"question\":\"How are refunds handled?\"}";

    @Autowired private MockMvc mvc;
    @Autowired private JwtEncoder jwtEncoder;

    @MockitoBean private RagService ragService;
    @MockitoBean private RagStreamService streamService;
    @MockitoBean private ChatRateLimiter rateLimiter;
    @MockitoBean private ClientRegistrationRepository clientRegistrationRepository;
    @MockitoBean private OAuth2LoginSuccessHandler oAuth2LoginSuccessHandler;

    private String token(String subject, Instant exp) {
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .subject(subject)
                .issuer("codesentinel-test") // Aud is required
                .audience(java.util.List.of("codesentinel-api"))
                .issuedAt(exp.minusSeconds(900))
                .expiresAt(exp)
                .claim("roles", List.of("USER"))
                .build();
        return jwtEncoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }

    private static MockHttpServletRequestBuilder stream() {
        return post("/api/chat/stream")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .content(BODY);
    }

    @Test
    void noTokenIs401AndNothingRuns() throws Exception {
        mvc.perform(stream())
                .andExpect(request().asyncNotStarted())
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(ragService, rateLimiter);
        verify(streamService, never()).start(any(RagService.Admission.class), any());
    }

    @Test
    void garbageOrExpiredTokenIs401() throws Exception {
        mvc.perform(stream().header(HttpHeaders.AUTHORIZATION, "Bearer not.a.jwt"))
                .andExpect(status().isUnauthorized());
        mvc.perform(stream().header(HttpHeaders.AUTHORIZATION,
                        "Bearer " + token("42", Instant.now().minusSeconds(120))))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(ragService, rateLimiter);
        verify(streamService, never()).start(any(RagService.Admission.class), any());
    }

    @Test
    void nonNumericSubjectIs401NotA500() throws Exception {
        mvc.perform(stream().header(HttpHeaders.AUTHORIZATION,
                        "Bearer " + token("not-a-number", Instant.now().plusSeconds(600))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_TOKEN"));
        verifyNoInteractions(ragService, rateLimiter);
        verify(streamService, never()).start(any(RagService.Admission.class), any());
    }

    @Test
    void rateLimitIs429ProblemJsonEvenWhenClientAcceptsOnlyEventStream() throws Exception {
        doThrow(new RateLimitExceededException(9)).when(rateLimiter).acquire(42L);

        mvc.perform(stream().header(HttpHeaders.AUTHORIZATION,
                        "Bearer " + token("42", Instant.now().plusSeconds(600))))
                .andExpect(request().asyncNotStarted())
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "9"));
        verifyNoInteractions(ragService);
        verify(streamService, never()).start(any(RagService.Admission.class), any());
    }

    /**
     * A valid token streams through the real filter chain, including the ASYNC dispatch
     * that Spring MVC performs when the emitter completes. A rejected async dispatch would
     * try to send 401/403 on the already-committed SSE response and fail this test.
     */
    @Test
    void validTokenStreamsMetaAndDoneThroughTheSecurityChainIncludingAsyncDispatch() throws Exception {
        // Admission before the response; the stream prepares the answer and sends status events
        RagService.Admission admission = mock(RagService.Admission.class);
        when(ragService.admitStream(eq(42L), eq(1L), anyString(), anyList())).thenReturn(admission);
        when(streamService.transportTimeoutMillis(admission)).thenReturn(5_000L);
        when(streamService.start(eq(admission), any())).thenAnswer(inv -> {
            RagStreamService.Sink sink = inv.getArgument(1);
            sink.send(new RagStreamEvent.Status(RagStreamEvent.Status.UNDERSTANDING, null, 3));
            sink.send(new RagStreamEvent.Status(RagStreamEvent.Status.READING,
                    new RagStreamEvent.Status.Detail(12, 7), 900));
            sink.send(new RagStreamEvent.Meta("req-1", 1, 1, 1, 0.2));
            sink.send(new RagStreamEvent.Token("Refunds use apply [1]."));
            sink.send(new RagStreamEvent.Done(true, true, List.of(), null, "gpt-test", 5, "Refunds use apply [1]."));
            sink.complete();
            return mock(RagStreamService.Handle.class);
        });

        MvcResult r = mvc.perform(stream().header(HttpHeaders.AUTHORIZATION,
                        "Bearer " + token("42", Instant.now().plusSeconds(600))))
                .andExpect(request().asyncStarted())
                .andReturn();
        mvc.perform(asyncDispatch(r))
                .andExpect(status().isOk());

        assertThat(r.getResponse().getContentType()).startsWith(MediaType.TEXT_EVENT_STREAM_VALUE);
        String body = r.getResponse().getContentAsString();
        assertThat(body).contains("event:status").contains("event:meta").contains("event:token").contains("event:done")
                .doesNotContain("event:error");
        assertThat(body).contains("\"stage\":\"reading\"").contains("\"excerpts\":12").contains("\"files\":7");
        assertThat(body.indexOf("event:status")).isLessThan(body.indexOf("event:meta"));
        assertThat(body.indexOf("event:meta")).isLessThan(body.indexOf("event:done"));
        // Never cached, never buffered by a proxy, never compressed
        assertThat(r.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-cache, no-store");
        assertThat(r.getResponse().getHeader("X-Accel-Buffering")).isEqualTo("no");
        assertThat(r.getResponse().getHeader(HttpHeaders.CONTENT_ENCODING)).isNull();
        verify(rateLimiter, times(1)).acquire(42L);
        verify(streamService, times(1)).start(eq(admission), any());
    }

    @Test
    void getIsNotAllowed() throws Exception {
        mvc.perform(get("/api/chat/stream").header(HttpHeaders.AUTHORIZATION,
                        "Bearer " + token("42", Instant.now().plusSeconds(600))))
                .andExpect(status().isMethodNotAllowed());
        verifyNoInteractions(ragService);
        verify(streamService, never()).start(any(RagService.Admission.class), any());
    }
}
