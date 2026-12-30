package io.github.syedayan990.codesentinel.agent.api;

import io.github.syedayan990.codesentinel.agent.AgentProperties;
import io.github.syedayan990.codesentinel.agent.AgentRunRepository;
import io.github.syedayan990.codesentinel.agent.AgentRunService;
import io.github.syedayan990.codesentinel.agent.AgentRunStatus;
import io.github.syedayan990.codesentinel.agent.AgentWorker;
import io.github.syedayan990.codesentinel.budget.BudgetUnavailableException;
import io.github.syedayan990.codesentinel.budget.DailyBudgetExceededException;
import io.github.syedayan990.codesentinel.budget.RecordingLedger;
import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.common.GlobalExceptionHandler;
import io.github.syedayan990.codesentinel.common.RateLimitExceededException;
import io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimiter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code maxTokens} validation and the budget's HTTP errors on {@code POST /api/agent/runs}
 * (standalone MockMvc with the real GlobalExceptionHandler; no Spring context, database or Redis).
 */
class AgentRunBudgetApiTest {

    private static final UUID RUN = UUID.fromString("00000000-0000-0000-0000-0000000000a9");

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
        Jwt jwt = Jwt.withTokenValue("unit-test-placeholder").header("alg", "none").subject("42").build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static AgentRunRepository.RunRow row() {
        return new AgentRunRepository.RunRow(RUN, 42L, 2L, "Review PR #3", 3, AgentRunStatus.QUEUED, 8, 0, null, null,
                null, null, Instant.parse("2026-12-24T00:00:00Z"), null, null);
    }

    private ResultActions create(String body) throws Exception {
        return mvc.perform(post("/api/agent/runs").contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    void maxTokensBelow8000IsA400BeforeAnyWork() throws Exception {
        for (int bad : new int[]{7999, 3000, 1500, 0, -1, 1_000_001}) {
            create("{\"repoId\":2,\"goal\":\"Review PR #3\",\"maxTokens\":" + bad + "}")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
        verifyNoInteractions(service);
        verify(rateLimiter, never()).acquire(anyLong());
    }

    @Test
    void maxTokens8000IsAcceptedAndPassedToTheService() throws Exception {
        when(service.start(42L, 2L, "Review PR #3", null, null, 8000)).thenReturn(row());
        create("{\"repoId\":2,\"goal\":\"Review PR #3\",\"maxTokens\":8000}").andExpect(status().isAccepted());
        verify(service).start(42L, 2L, "Review PR #3", null, null, 8000);

        // without maxTokens the pre-Part-10 call shape is used (the configured budget)
        when(service.start(42L, 2L, "Review PR #3", null, null)).thenReturn(row());
        create("{\"repoId\":2,\"goal\":\"Review PR #3\"}").andExpect(status().isAccepted());
        verify(service).start(42L, 2L, "Review PR #3", null, null);
    }

    @Test
    void anExhaustedDailyBudgetIs429WithItsOwnCodeAndRetryAfter() throws Exception {
        when(service.start(42L, 2L, "Review PR #3", null, null)).thenThrow(new DailyBudgetExceededException(5400));
        create("{\"repoId\":2,\"goal\":\"Review PR #3\"}")
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "5400"))
                .andExpect(jsonPath("$.code").value("DAILY_TOKEN_BUDGET_EXCEEDED"))
                .andExpect(jsonPath("$.retryAfterSeconds").value(5400));
    }

    @Test
    void anUnavailableBudgetStoreIsASafe503() throws Exception {
        when(service.start(42L, 2L, "Review PR #3", null, null)).thenThrow(new BudgetUnavailableException());
        create("{\"repoId\":2,\"goal\":\"Review PR #3\"}")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("TOKEN_BUDGET_UNAVAILABLE"))
                .andExpect(jsonPath("$.detail").value(BudgetUnavailableException.MESSAGE));
    }

    @Test
    void theRequestRateLimitStaysIndependentOfTheTokenBudget() throws Exception {
        doThrow(new RateLimitExceededException(30)).when(rateLimiter).acquire(42L);
        create("{\"repoId\":2,\"goal\":\"Review PR #3\",\"maxTokens\":8000}")
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(header().string("Retry-After", "30"));
        verifyNoInteractions(service);        // the rate limit is checked first and alone
    }

    // ------------------------------------------------------------------ service-level rules

    @Test
    void theServiceRefusesABudgetAboveTheConfiguredTotalAndChecksTheDailyBudgetEarly() {
        AgentRunRepository runs = mock(AgentRunRepository.class);
        when(runs.findOwnedRepo(42L, 2L)).thenReturn(Optional.of(new AgentRunRepository.RepoRef(2L, "o/r", "READY",
                "b".repeat(40))));
        RecordingLedger ledger = new RecordingLedger(100);
        ledger.reserve(42L, 100, "already spent");
        AgentRunService real = new AgentRunService(runs, AgentProperties.defaults(), mock(AgentWorker.class), ledger);

        int configured = AgentProperties.defaults().maxTotalTokens();
        assertThatThrownBy(() -> real.start(42L, 2L, "Review PR #3", null, null, configured + 1))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("INVALID_TOKEN_BUDGET"));
        assertThatThrownBy(() -> real.start(42L, 2L, "Review PR #3", null, null, 7999))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("INVALID_TOKEN_BUDGET"));
        assertThatThrownBy(() -> real.start(42L, 2L, "Review PR #3", null, null, 8000))
                .isInstanceOf(DailyBudgetExceededException.class);       // nothing left today: refused before queueing
        verify(runs, never()).insertQueued(anyLong(), anyLong(), anyString(), anyInt(), anyInt(), any());
        verify(runs, never()).insertQueued(anyLong(), anyLong(), anyString(), anyInt(), anyInt());
    }

    @Test
    void theServiceStoresTheRunBudget() {
        AgentRunRepository runs = mock(AgentRunRepository.class);
        when(runs.findOwnedRepo(42L, 2L)).thenReturn(Optional.of(new AgentRunRepository.RepoRef(2L, "o/r", "READY",
                "b".repeat(40))));
        when(runs.insertQueued(eq(42L), eq(2L), eq("Review PR #3"), eq(3), anyInt(), eq(8000))).thenReturn(RUN);
        when(runs.findRun(RUN, 42L)).thenReturn(Optional.of(row()));
        AgentRunService real = new AgentRunService(runs, AgentProperties.defaults(), mock(AgentWorker.class),
                new RecordingLedger(200_000));

        assertThat(real.start(42L, 2L, "Review PR #3", null, null, 8000).id()).isEqualTo(RUN);
        verify(runs).insertQueued(eq(42L), eq(2L), eq("Review PR #3"), eq(3), anyInt(), eq(8000));
    }
}
