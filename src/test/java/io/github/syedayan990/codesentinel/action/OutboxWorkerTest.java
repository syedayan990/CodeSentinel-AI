package io.github.syedayan990.codesentinel.action;

import io.github.syedayan990.codesentinel.action.ApprovalRepository.ApprovalRow;
import io.github.syedayan990.codesentinel.action.OutboxRepository.Claimed;
import io.github.syedayan990.codesentinel.agent.AgentRunStatus;
import io.github.syedayan990.codesentinel.audit.AuditLog;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Step 11 preflight B1: the worker fences every outcome with the claim's own lease token (offline). */
class OutboxWorkerTest {

    private static final String T1 = "11111111-aaaa-4bbb-8ccc-000000000001";
    private static final String T2 = "22222222-aaaa-4bbb-8ccc-000000000002";
    private static final String URL = "https://github.com/o/r/issues/";

    private OutboxRepository outbox;
    private ApprovalRepository approvals;
    private GitHubActionClient github;
    private OutboxWorker worker;

    @BeforeEach
    void setUp() {
        outbox = mock(OutboxRepository.class);
        approvals = mock(ApprovalRepository.class);
        github = mock(GitHubActionClient.class);
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        worker = new OutboxWorker(outbox, approvals, mock(ApprovalService.class), github, mock(AuditLog.class),
                ActionProperties.defaults(), tm);
        when(approvals.transitionRun(any(), any(), any(), any())).thenReturn(true);
        when(outbox.markDone(anyLong(), anyString(), anyString(), anyString())).thenReturn(true);
        when(outbox.markRetry(anyLong(), anyString(), any(), any())).thenReturn(true);
        when(outbox.markFailed(anyLong(), anyString(), any())).thenReturn(true);
        when(outbox.failExpiredExhausted(anyInt())).thenReturn(List.of());
    }

    /** An APPROVED issue approval whose stored hash matches its payload. */
    private UUID approved(ApprovalStatus status) {
        UUID id = UUID.randomUUID();
        ActionDraft d = ActionDraft.of(id, ActionType.CREATE_ISSUE, "Title", null, "Body");
        when(approvals.findForExecution(id)).thenReturn(Optional.of(new ApprovalRow(id, UUID.randomUUID(), 7L, 2L,
                "o/r", false, ActionType.CREATE_ISSUE, d.title(), null, d.body(), d.sha256(), status, 7L,
                Instant.now(), Instant.now(), Instant.now().plusSeconds(3600), false, Set.of(), Set.of())));
        return id;
    }

    private static Claimed claim(long id, UUID approval, int attempts, String token) {
        return new Claimed(id, approval, attempts, 5, Instant.now(), token);
    }

    @Test
    void doneUsesTheClaimsOwnTokenNeverTheProcessId() {
        UUID a = approved(ApprovalStatus.APPROVED);
        when(github.createIssue(7L, "o/r", "Title", findBody(a))).thenReturn(new GitHubActionClient.Created("42", URL + 42));

        worker.process(claim(9L, a, 1, T1));

        verify(outbox).markDone(9L, T1, "42", URL + 42);
        verify(outbox, never()).markDone(anyLong(), eq(worker.workerId()), anyString(), anyString());
        verify(approvals).transitionRun(any(), eq(AgentRunStatus.EXECUTING), eq(AgentRunStatus.COMPLETED), eq(null));
    }

    @Test
    void retryAndFailUseTheClaimsOwnToken() {
        UUID a = approved(ApprovalStatus.APPROVED);
        doThrow(new GitHubActionException(ActionErrorCode.GITHUB_UNAVAILABLE, true))
                .when(github).createIssue(anyLong(), anyString(), anyString(), anyString());
        worker.process(claim(9L, a, 1, T1));
        verify(outbox).markRetry(eq(9L), eq(T1), eq(ActionErrorCode.GITHUB_UNAVAILABLE), any(Duration.class));

        UUID b = approved(ApprovalStatus.APPROVED);
        doThrow(new GitHubActionException(ActionErrorCode.GITHUB_NOT_FOUND, false))
                .when(github).createIssue(anyLong(), anyString(), anyString(), anyString());
        worker.process(claim(10L, b, 1, T2));
        verify(outbox).markFailed(10L, T2, ActionErrorCode.GITHUB_NOT_FOUND);

        // a row whose approval is not APPROVED is failed under its own token, without any GitHub call
        UUID c = approved(ApprovalStatus.REJECTED);
        String rejectedBody = findBody(c);
        worker.process(claim(11L, c, 1, T1));
        verify(outbox).markFailed(11L, T1, ActionErrorCode.APPROVAL_NOT_APPROVED);
        verify(github, never()).createIssue(anyLong(), anyString(), eq("Title"), eq(rejectedBody));
    }

    @Test
    void eachClaimInAPollIsFencedWithItsOwnToken() {
        UUID a = approved(ApprovalStatus.APPROVED);
        UUID b = approved(ApprovalStatus.APPROVED);
        when(outbox.claimDue(any(Duration.class), eq(1)))
                .thenReturn(List.of(claim(1L, a, 1, T1)), List.of(claim(2L, b, 1, T2)), List.of());
        when(github.createIssue(anyLong(), anyString(), anyString(), anyString()))
                .thenReturn(new GitHubActionClient.Created("1", URL + 1), new GitHubActionClient.Created("2", URL + 2));

        worker.pollOnce();

        verify(outbox).markDone(1L, T1, "1", URL + 1);
        verify(outbox).markDone(2L, T2, "2", URL + 2);
        verify(outbox, never()).markDone(eq(1L), eq(T2), anyString(), anyString());
        verify(outbox, never()).markDone(eq(2L), eq(T1), anyString(), anyString());
    }

    private String findBody(UUID approvalId) {
        return approvals.findForExecution(approvalId).orElseThrow().body();
    }
}
