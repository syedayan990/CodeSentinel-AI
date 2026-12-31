package io.github.syedayan990.codesentinel.rag.api;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.common.GlobalExceptionHandler;
import io.github.syedayan990.codesentinel.rag.RagService;
import io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimiter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP-level tests of ChatController with standalone MockMvc: real request
 * binding, @Valid, GlobalExceptionHandler and @AuthenticationPrincipal
 * resolution - but no Spring context, no security filter chain and no
 * infrastructure. The JWT is a local object placed in the SecurityContext.
 * Filter-chain authentication (401) is covered by ChatControllerSecurityTest.
 *
 * NOTE: only GlobalExceptionHandler is registered here, so the VALIDATION_ERROR /
 * INVALID_REQUEST_BODY bodies asserted below describe that handler in isolation.
 * In the running app Boot's ProblemDetailsExceptionHandler currently wins for
 * those exceptions (see ChatControllerSecurityTest#knownIssue_...).
 */
@ExtendWith(MockitoExtension.class)
class ChatControllerTest {

    @Mock
    private RagService ragService;

    @Mock
    private ChatRateLimiter rateLimiter;

    private MockMvc mvc;

    private static ChatAnswer answer() {
        return new ChatAnswer("Refunds are in Refund.apply [1].", true, false,
                List.of(Citation.of(1, "octo/shop", "0123456789abcdef0123456789abcdef01234567",
                        "src/Refund.java", 1, 9, "Refund.apply")),
                true, "gpt-test", new UsageInfo(1, 2, 3), new RetrievalStats(2, 1, 2, 0.2), 5);
    }

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new ChatController(ragService, rateLimiter))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .build();

        Jwt jwt = Jwt.withTokenValue("unit-test-placeholder")
                .header("alg", "none")
                .subject("42")
                .build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private ResultActions postChat(String json) throws Exception {
        return mvc.perform(post("/api/chat").contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions expectValidationError(String json, String field) throws Exception {
        ResultActions r = postChat(json)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors[*].field").value(org.hamcrest.Matchers.hasItem(field)));
        verifyNoInteractions(ragService);
        return r;
    }

    @Test
    void missingRepoIdIs400() throws Exception {
        expectValidationError("{\"question\":\"How are refunds handled?\"}", "repoId");
    }

    @Test
    void missingQuestionIs400() throws Exception {
        expectValidationError("{\"repoId\":1}", "question");
    }

    @Test
    void nullQuestionIs400() throws Exception {
        expectValidationError("{\"repoId\":1,\"question\":null}", "question");
    }

    @Test
    void blankQuestionIs400() throws Exception {
        expectValidationError("{\"repoId\":1,\"question\":\"   \"}", "question");
    }

    @Test
    void tooShortQuestionIs400() throws Exception {
        expectValidationError("{\"repoId\":1,\"question\":\"ab\"}", "question");
    }

    @Test
    void tooLongQuestionIs400() throws Exception {
        expectValidationError("{\"repoId\":1,\"question\":\"" + "x".repeat(2001) + "\"}", "question");
    }

    @Test
    void validationErrorDoesNotEchoTheQuestion() throws Exception {
        expectValidationError("{\"repoId\":1,\"question\":\"Zq\"}", "question")
                .andExpect(content().string(not(containsString("Zq"))));
    }

    @Test
    void malformedJsonOrWrongTypesAre400InvalidRequestBody() throws Exception {
        for (String body : List.of("{not json", "", "{\"repoId\":\"abc\",\"question\":\"How?\"}")) {
            postChat(body)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST_BODY"));
        }
        verifyNoInteractions(ragService);
    }

    @Test
    void validRequestIs200AndUsesAuthenticatedSubjectAsUserId() throws Exception {
        when(ragService.ask(42L, 1L, "How are refunds handled?", List.of())).thenReturn(answer());

        postChat("{\"repoId\":1,\"question\":\"How are refunds handled?\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.found").value(true))
                .andExpect(jsonPath("$.grounded").value(false))
                .andExpect(jsonPath("$.citations[0].id").value(1))
                .andExpect(jsonPath("$.citations[0].url").value(containsString("/blob/0123456789abcdef")));

        verify(ragService).ask(42L, 1L, "How are refunds handled?", List.of());
    }

    @Test
    void imageTextIsPassedOnSeparatelyFromTheQuestion() throws Exception {
        when(ragService.ask(42L, 1L, "Why does this fail?", List.of(), "Text in image:\nNPE")).thenReturn(answer());

        postChat("{\"repoId\":1,\"question\":\"Why does this fail?\",\"imageText\":\"Text in image:\\nNPE\"}")
                .andExpect(status().isOk());

        verify(ragService).ask(42L, 1L, "Why does this fail?", List.of(), "Text in image:\nNPE");
    }

    @Test
    void tooLongImageTextIs400() throws Exception {
        expectValidationError("{\"repoId\":1,\"question\":\"Why?\",\"imageText\":\"" + "x".repeat(2001) + "\"}",
                "imageText");
    }

    @Test
    void boundaryLengthsAreAccepted() throws Exception {
        when(ragService.ask(anyLong(), anyLong(), anyString(), anyList())).thenReturn(answer());

        postChat("{\"repoId\":1,\"question\":\"abc\"}").andExpect(status().isOk());
        postChat("{\"repoId\":1,\"question\":\"" + "x".repeat(2000) + "\"}").andExpect(status().isOk());
    }

    @Test
    void repoNotFoundMapsTo404() throws Exception {
        when(ragService.ask(any(), any(), any(), any())).thenThrow(
                new ApiException(HttpStatus.NOT_FOUND, "REPO_NOT_FOUND", "Repository not found."));

        postChat("{\"repoId\":99,\"question\":\"How are refunds handled?\"}")
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("REPO_NOT_FOUND"));
    }

    @Test
    void repoNotIndexedMapsTo409() throws Exception {
        when(ragService.ask(any(), any(), any(), any())).thenThrow(
                new ApiException(HttpStatus.CONFLICT, "REPO_NOT_INDEXED", "not indexed"));

        postChat("{\"repoId\":1,\"question\":\"How are refunds handled?\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REPO_NOT_INDEXED"));
    }

    @Test
    void llmUnavailableMapsTo502WithGenericBody() throws Exception {
        when(ragService.ask(any(), any(), any(), any())).thenThrow(new ApiException(
                HttpStatus.BAD_GATEWAY, "LLM_UNAVAILABLE",
                "The AI model is temporarily unavailable. Please try again."));

        postChat("{\"repoId\":1,\"question\":\"How are refunds handled?\"}")
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("LLM_UNAVAILABLE"))
                .andExpect(content().string(not(containsString("sk-"))))
                .andExpect(content().string(not(containsString("Exception"))));
    }

    @Test
    void unexpectedErrorIsGeneric500WithoutInternalMessage() throws Exception {
        when(ragService.ask(any(), any(), any(), any())).thenThrow(
                new IllegalArgumentException("Question embedding must contain exactly 1536 dimensions."));

        postChat("{\"repoId\":1,\"question\":\"How are refunds handled?\"}")
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"))
                .andExpect(content().string(not(containsString("1536"))));
    }
}
