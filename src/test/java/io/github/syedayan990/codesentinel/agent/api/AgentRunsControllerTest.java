package io.github.syedayan990.codesentinel.agent.api;

import io.github.syedayan990.codesentinel.action.ApprovalDecision;
import io.github.syedayan990.codesentinel.action.ApprovalService;
import io.github.syedayan990.codesentinel.action.ApprovalStatus;
import io.github.syedayan990.codesentinel.agent.AgentRunRepository;
import io.github.syedayan990.codesentinel.agent.AgentRunStatus;
import io.github.syedayan990.codesentinel.agent.AgentWorker;
import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.repos.PageResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** GET /api/agent-runs and the cancel state machine (repository, approvals and worker are mocks). */
class AgentRunsControllerTest {

    private static final long USER = 7L;
    private static final UUID RUN = UUID.fromString("0b9f3c2e-4d5a-4f6b-8c7d-9e0f1a2b3c4d");

    private final AgentRunRepository runs = mock(AgentRunRepository.class);
    private final ApprovalService approvals = mock(ApprovalService.class);
    private final AgentWorker worker = mock(AgentWorker.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<AgentWorker> workerProvider = mock(ObjectProvider.class);
    private final AgentRunsController controller;

    AgentRunsControllerTest() {
        when(workerProvider.getIfAvailable()).thenReturn(worker);
        controller = new AgentRunsController(runs, approvals, workerProvider);
    }

    private static Jwt jwt(long user) {
        return Jwt.withTokenValue("t").header("alg", "none").subject(String.valueOf(user)).build();
    }

    private static AgentRunRepository.RunSummary run(AgentRunStatus status) {
        return new AgentRunRepository.RunSummary(RUN, 11L, "REVIEW", 57, status, 2, 8, 1200, null,
                Instant.parse("2026-12-28T10:00:00Z"), null, null);
    }

    private static void assertCode(Runnable r, HttpStatus status, String code) {
        assertThatThrownBy(r::run).isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(status))
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo(code));
    }

    @Test
    void theListIsTheUsersNewestFirstPagedAndFilterable() {
        when(runs.listSummaries(USER, 11L, AgentRunStatus.RUNNING, 20, 40)).thenReturn(List.of(run(AgentRunStatus.RUNNING)));
        when(runs.countSummaries(USER, 11L, AgentRunStatus.RUNNING)).thenReturn(41L);

        PageResponse<AgentRunRepository.RunSummary> page = controller.list(jwt(USER), 11L, "running", 2, 20);

        assertThat(page.items()).hasSize(1);
        assertThat(page.total()).isEqualTo(41);
        assertThat(AgentRunRepository.RunSummary.class.getRecordComponents())
                .extracting(c -> c.getName()).doesNotContain("goal", "result", "resultJson", "model");
        assertCode(() -> controller.list(jwt(USER), null, "NOPE", 0, 20), HttpStatus.BAD_REQUEST, "INVALID_STATUS");
        assertCode(() -> controller.list(jwt(USER), null, null, 0, 51), HttpStatus.BAD_REQUEST, "INVALID_PAGE");
        assertCode(() -> controller.list(jwt(USER), null, null, -1, 20), HttpStatus.BAD_REQUEST, "INVALID_PAGE");
    }

    @Test
    void theListQueryIsUserScopedAndHidesDisconnectedRepositories() {
        String sql = (String) ReflectionTestUtils.getField(AgentRunRepository.class, "SUMMARY_WHERE");
        assertThat(sql).contains("r.user_id = ?").contains("p.status <> 'DISCONNECTED'");
        String list = (String) ReflectionTestUtils.getField(AgentRunRepository.class, "LIST_SUMMARIES");
        assertThat(list).contains("ORDER BY r.created_at DESC").doesNotContain("goal").doesNotContain("result");
    }

    @Test
    void aQueuedOrRunningRunIsCancelledAndAWorkerOnThisInstanceStopsAtOnce() {
        when(runs.findSummary(USER, RUN)).thenReturn(Optional.of(run(AgentRunStatus.RUNNING)),
                Optional.of(run(AgentRunStatus.CANCELLED)));
        when(runs.cancelActive(RUN, USER)).thenReturn(true);

        assertThat(controller.cancel(jwt(USER), RUN.toString()).status()).isEqualTo(AgentRunStatus.CANCELLED);
        verify(worker).requestStop(RUN);
    }

    @Test
    void cancellingAnAlreadyCancelledRunIsIdempotent() {
        when(runs.findSummary(USER, RUN)).thenReturn(Optional.of(run(AgentRunStatus.CANCELLED)));
        assertThat(controller.cancel(jwt(USER), RUN.toString()).status()).isEqualTo(AgentRunStatus.CANCELLED);
        verify(runs, never()).cancelActive(any(), anyLong());
    }

    @Test
    void aFinishedRunIs409AndAnExecutingActionIs409() {
        for (AgentRunStatus done : List.of(AgentRunStatus.COMPLETED, AgentRunStatus.FAILED, AgentRunStatus.INCOMPLETE,
                AgentRunStatus.BUDGET_EXCEEDED, AgentRunStatus.STEP_LIMIT_REACHED)) {
            when(runs.findSummary(USER, RUN)).thenReturn(Optional.of(run(done)));
            assertCode(() -> controller.cancel(jwt(USER), RUN.toString()), HttpStatus.CONFLICT, "RUN_FINISHED");
        }
        when(runs.findSummary(USER, RUN)).thenReturn(Optional.of(run(AgentRunStatus.EXECUTING)));
        assertCode(() -> controller.cancel(jwt(USER), RUN.toString()), HttpStatus.CONFLICT, "RUN_EXECUTING");
        verify(runs, never()).cancelActive(any(), anyLong());
    }

    @Test
    void aRunThatFinishesWhileBeingCancelledIsReportedAsFinished() {
        when(runs.findSummary(USER, RUN)).thenReturn(Optional.of(run(AgentRunStatus.RUNNING)),
                Optional.of(run(AgentRunStatus.COMPLETED)));
        when(runs.cancelActive(RUN, USER)).thenReturn(false);
        assertCode(() -> controller.cancel(jwt(USER), RUN.toString()), HttpStatus.CONFLICT, "RUN_FINISHED");
        verify(worker, never()).requestStop(any());
    }

    @Test
    void aRunWaitingForApprovalHasItsPendingApprovalRejected() {
        UUID approval = UUID.randomUUID();
        ApprovalService.ApprovalView view = mock(ApprovalService.ApprovalView.class);
        when(view.id()).thenReturn(approval);
        when(runs.findSummary(USER, RUN)).thenReturn(Optional.of(run(AgentRunStatus.WAITING_APPROVAL)),
                Optional.of(run(AgentRunStatus.CANCELLED)));
        when(approvals.list(USER, ApprovalStatus.PENDING, RUN)).thenReturn(List.of(view));

        assertThat(controller.cancel(jwt(USER), RUN.toString()).status()).isEqualTo(AgentRunStatus.CANCELLED);
        verify(approvals).decide(USER, approval, ApprovalDecision.REJECT, false);
    }

    @Test
    void anotherUsersOrAnUnknownRunIs404() {
        when(runs.findSummary(eq(8L), any())).thenReturn(Optional.empty());
        assertCode(() -> controller.cancel(jwt(8L), RUN.toString()), HttpStatus.NOT_FOUND, "AGENT_RUN_NOT_FOUND");
        assertCode(() -> controller.cancel(jwt(USER), "not-a-uuid"), HttpStatus.NOT_FOUND, "AGENT_RUN_NOT_FOUND");
        verify(approvals, never()).decide(anyLong(), any(), any(), anyBoolean());
    }

    @Test
    void theCancelSqlOnlyTouchesTheUsersQueuedOrRunningRunAndInterruptsItsStartedSteps() {
        String sql = (String) ReflectionTestUtils.getField(AgentRunRepository.class, "CANCEL_ACTIVE");
        assertThat(sql).contains("WHERE id = ? AND user_id = ? AND status IN ('QUEUED', 'RUNNING')")
                .contains("SET status = 'INTERRUPTED'").contains("error_code = 'CANCELLED_BY_USER'");
    }
}
