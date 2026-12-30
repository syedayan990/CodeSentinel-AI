package io.github.syedayan990.codesentinel.agent.api;

import io.github.syedayan990.codesentinel.agent.AgentRunRepository;
import io.github.syedayan990.codesentinel.agent.AgentRunService;
import io.github.syedayan990.codesentinel.agent.AgentRunStatus;
import io.github.syedayan990.codesentinel.agent.AgentStepStatus;
import io.github.syedayan990.codesentinel.agent.review.ReviewReport;
import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.common.GlobalExceptionHandler;
import io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimiter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP behaviour with standalone MockMvc (same approach as ChatControllerTest): real binding,
 * {@code @Valid}, GlobalExceptionHandler and JWT principal resolution; no Spring context or database.
 */
class AgentRunControllerTest {

    private static final UUID RUN = UUID.fromString("00000000-0000-0000-0000-0000000000e1");
    private AgentRunService service;
    private ChatRateLimiter rateLimiter;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = mock(AgentRunService.class);
        rateLimiter = mock(ChatRateLimiter.class);
        mvc = MockMvcBuilders.standaloneSetup(new AgentRunController(service, rateLimiter, JsonMapper.builder().build()))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .build();
        authenticate("42");
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticate(String subject) {
        Jwt jwt = Jwt.withTokenValue("unit-test-placeholder").header("alg", "none").subject(subject).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    private static AgentRunRepository.RunRow row(AgentRunStatus status, String resultJson) {
        return new AgentRunRepository.RunRow(RUN, 42L, 2L, "Review PR #3", 3, status, 8, 2, 1234, "gpt-5.4-mini",
                resultJson, null, Instant.parse("2026-12-21T00:00:00Z"), null, null);
    }

    private ResultActions create(String body) throws Exception {
        return mvc.perform(post("/api/agent/runs").contentType(MediaType.APPLICATION_JSON).content(body));
    }

    // ------------------------------------------------------------------ POST

    @Test
    void acceptedRunIs202AndIdentityComesFromTheToken() throws Exception {
        when(service.start(42L, 2L, "Review PR #3", null, 5)).thenReturn(row(AgentRunStatus.QUEUED, null));
        create("{\"repoId\":2,\"goal\":\"Review PR #3\",\"maxSteps\":5,\"userId\":99}")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.id").value(RUN.toString()))
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.prNumber").value(3))
                .andExpect(jsonPath("$.steps").isEmpty());
        verify(rateLimiter).acquire(42L);
        verify(service).start(42L, 2L, "Review PR #3", null, 5);   // the body's userId is ignored
    }

    @Test
    void invalidFieldsAre400BeforeAnyWork() throws Exception {
        for (String body : List.of("{\"goal\":\"Review PR #3\"}", "{\"repoId\":0,\"goal\":\"Review PR #3\"}",
                "{\"repoId\":2,\"goal\":\"  \"}", "{\"repoId\":2,\"goal\":\"" + "g".repeat(501) + "\"}",
                "{\"repoId\":2,\"goal\":\"x\",\"prNumber\":0}", "{\"repoId\":2,\"goal\":\"x\",\"maxSteps\":0}",
                "{\"repoId\":2,\"goal\":\"x\",\"maxSteps\":50}")) {
            create(body).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
        create("not json").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST_BODY"));
        verifyNoInteractions(service);
        verify(rateLimiter, never()).acquire(anyLong());
    }

    @Test
    void serviceErrorsKeepTheirSafeCodes() throws Exception {
        when(service.start(42L, 2L, "Review PR #3", null, null)).thenThrow(new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
                "AGENT_BUSY", "The review queue is full. Please try again later."));
        create("{\"repoId\":2,\"goal\":\"Review PR #3\"}")
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("AGENT_BUSY"));
        when(service.start(42L, 9L, "Review PR #3", null, null)).thenThrow(new ApiException(HttpStatus.NOT_FOUND,
                "REPO_NOT_FOUND", "Repository not found."));
        create("{\"repoId\":9,\"goal\":\"Review PR #3\"}")
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("REPO_NOT_FOUND"));
    }

    @Test
    void nonNumericSubjectIs401() throws Exception {
        authenticate("not-a-number");
        create("{\"repoId\":2,\"goal\":\"Review PR #3\"}")
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("INVALID_TOKEN"));
        verifyNoInteractions(service);
    }

    // ------------------------------------------------------------------ GET

    @Test
    void ownerGetsTheRunWithSafeStepsAndTheValidatedReport() throws Exception {
        ReviewReport report = new ReviewReport("One bug.", List.of(new ReviewReport.ValidatedFinding("src/A.java", 2,
                ReviewReport.Scope.LINE, ReviewReport.Severity.HIGH, "Division by zero", "Always throws.", null)),
                new ReviewReport.Validation(2, 1, Map.of("FILE_NOT_IN_PR", 1), false));
        String resultJson = JsonMapper.builder().build().writeValueAsString(report);
        when(service.get(42L, RUN)).thenReturn(Optional.of(new AgentRunService.RunDetails(row(AgentRunStatus.COMPLETED, resultJson),
                List.of(new AgentRunRepository.StepRow(9L, 1, "readFile", "{\"path\":\"src/A.java\"}", AgentStepStatus.OK, 321,
                        null, Instant.parse("2026-12-21T00:00:01Z"), 15)))));
        mvc.perform(get("/api/agent/runs/" + RUN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.result.findings[0].file").value("src/A.java"))
                .andExpect(jsonPath("$.result.validation.rejected.FILE_NOT_IN_PR").value(1))
                .andExpect(jsonPath("$.steps[0].tool").value("readFile"))
                .andExpect(jsonPath("$.steps[0].outputChars").value(321))
                .andExpect(jsonPath("$.steps[0].input").doesNotExist())
                .andExpect(jsonPath("$.steps[0].id").doesNotExist())
                .andExpect(jsonPath("$.workerId").doesNotExist())
                .andExpect(jsonPath("$.userId").doesNotExist())
                .andExpect(content().string(not(containsString("src/A.java\"}"))));   // raw step input never shown
    }

    @Test
    void anotherUsersRunUnknownIdsAndMalformedIdsAreAllTheSame404() throws Exception {
        when(service.get(42L, RUN)).thenReturn(Optional.empty());
        mvc.perform(get("/api/agent/runs/" + RUN))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("AGENT_RUN_NOT_FOUND"));
        mvc.perform(get("/api/agent/runs/not-a-uuid"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("AGENT_RUN_NOT_FOUND"));
        verify(service, org.mockito.Mockito.times(1)).get(anyLong(), any());   // the malformed id never reached it
    }
}
