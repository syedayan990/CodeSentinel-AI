package in.CodeSentinel.CodeSentinel_AI.agent;

import in.CodeSentinel.CodeSentinel_AI.action.ActionDraft;
import in.CodeSentinel.CodeSentinel_AI.action.ActionType;
import in.CodeSentinel.CodeSentinel_AI.action.AgentActionDrafter;
import in.CodeSentinel.CodeSentinel_AI.guard.TaintLabel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Part 9 Step 4: AgentWorker opens an approval only for a WAITING_APPROVAL result that carries a draft (with
 * its taint), and keeps the Part 8 fail-closed handling. Mocked repository, reviewer and drafter.
 */
class AgentWorkerDraftTest {

    private static final String W = "unit-worker";
    private static final UUID RUN = UUID.fromString("00000000-0000-0000-0000-0000000000f1");
    private static final UUID SOURCE = UUID.fromString("00000000-0000-0000-0000-0000000000f2");

    private final AgentRunRepository runs = mock(AgentRunRepository.class);
    private final AgentReviewer reviewer = mock(AgentReviewer.class);
    private final AgentActionDrafter drafter = mock(AgentActionDrafter.class);
    private AgentWorker worker;
    private AgentRunRepository.RunRow row;

    @BeforeEach
    void setUp() {
        row = new AgentRunRepository.RunRow(RUN, 7L, 2L, "Open an issue", 3, AgentRunStatus.RUNNING, 2, 0, null, null,
                null, null, Instant.now(), Instant.now(), null);
        when(runs.claimQueued(eq(RUN), eq(W), any(), any())).thenReturn(true);
        when(runs.findRunForWorker(RUN, W)).thenReturn(Optional.of(row));
        when(runs.findSourceRunId(RUN)).thenReturn(Optional.of(SOURCE));
        when(runs.finishOwned(eq(RUN), eq(W), any(), any(), any(), any())).thenReturn(true);
        when(runs.renewLease(eq(RUN), eq(W), any())).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        if (worker != null) {
            worker.stop();
        }
    }

    private AgentWorker start(AgentActionDrafter d) {
        worker = new AgentWorker(runs, reviewer, new AgentWorkerProperties(1, 1, Duration.ofMinutes(5),
                Duration.ofMinutes(1), Duration.ofHours(1), Duration.ofMinutes(5), Duration.ofMinutes(30),
                Duration.ofSeconds(2)), W, d);
        worker.start();
        return worker;
    }

    private static AgentActionDrafter.Result waiting() {
        return new AgentActionDrafter.Result(
                new AgentReviewer.Outcome(AgentRunStatus.WAITING_APPROVAL, 40, null, null, false),
                ActionDraft.of(UUID.randomUUID(), ActionType.CREATE_ISSUE, "Bug", null, "Body"),
                Set.of(TaintLabel.UNTRUSTED_REPO_CONTENT, TaintLabel.INJECTION_SUSPECTED));
    }

    @Test
    void aWaitingResultWithADraftOpensTheApprovalWithTheWholeResult() {
        AgentActionDrafter.Result result = waiting();
        when(drafter.draft(eq(row), eq(SOURCE), eq(W), any())).thenReturn(result);
        when(drafter.open(row, W, 40, result)).thenReturn(true);

        start(drafter).execute(RUN);

        verify(drafter).open(row, W, 40, result);
        verify(runs, never()).finishOwned(any(), anyString(), any(), any(), any(), any());
        verify(reviewer, never()).review(any(), anyString(), any());
    }

    @Test
    void aFailedDraftIsFinishedAndNeverOpened() {
        when(drafter.draft(eq(row), eq(SOURCE), eq(W), any())).thenReturn(new AgentActionDrafter.Result(
                new AgentReviewer.Outcome(AgentRunStatus.FAILED, 10, null, AgentErrorCode.NO_ACTION_PROPOSED, false),
                null, Set.of()));

        start(drafter).execute(RUN);

        verify(drafter, never()).open(any(), anyString(), any(), any());
        verify(runs).finishOwned(RUN, W, AgentRunStatus.FAILED, 10, null, AgentErrorCode.NO_ACTION_PROPOSED);
    }

    @Test
    void aLostDraftWritesNothing() {
        when(drafter.draft(eq(row), eq(SOURCE), eq(W), any())).thenReturn(new AgentActionDrafter.Result(
                new AgentReviewer.Outcome(AgentRunStatus.FAILED, 10, null, AgentErrorCode.WORKER_LOST, true),
                null, Set.of()));

        start(drafter).execute(RUN);

        verify(drafter, never()).open(any(), anyString(), any(), any());
        verify(runs, never()).finishOwned(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    void aDrafterExceptionFailsTheRunAndOpensNothing() {
        when(drafter.draft(eq(row), eq(SOURCE), eq(W), any())).thenThrow(new IllegalStateException("boom"));

        start(drafter).execute(RUN);

        verify(drafter, never()).open(any(), anyString(), any(), any());
        verify(runs).finishOwned(RUN, W, AgentRunStatus.FAILED, 0, null, AgentErrorCode.INTERNAL_ERROR);
    }

    @Test
    void anActionRunWithoutADrafterFailsClosedAndIsNeverReviewed() {
        start(null).execute(RUN);

        verify(reviewer, never()).review(any(), anyString(), any());
        verify(runs).finishOwned(RUN, W, AgentRunStatus.FAILED, 0, null, AgentErrorCode.ACTION_FAILED);
    }
}
