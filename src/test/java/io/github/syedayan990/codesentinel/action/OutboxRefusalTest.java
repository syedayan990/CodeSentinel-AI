package io.github.syedayan990.codesentinel.action;

import io.github.syedayan990.codesentinel.action.ApprovalRepository.ApprovalRow;
import io.github.syedayan990.codesentinel.action.OutboxRepository.Claimed;
import io.github.syedayan990.codesentinel.audit.AuditLog;
import io.github.syedayan990.codesentinel.guard.OutputGuard.RiskFlag;
import io.github.syedayan990.codesentinel.guard.TaintLabel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Only a human-APPROVED approval (decidedBy set) whose payload still matches its approved
 * SHA-256 may reach GitHub. Mocked repositories and GitHub client; nothing is posted.
 */
class OutboxRefusalTest {

    private static final String TOKEN = "11111111-aaaa-4bbb-8ccc-000000000001";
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
        when(outbox.markFailed(anyLong(), anyString(), any())).thenReturn(true);
        when(outbox.failExpiredExhausted(anyInt())).thenReturn(List.of());
    }

    private static ApprovalRow row(ApprovalStatus status, Long decidedBy, boolean tampered) {
        UUID id = UUID.randomUUID();
        ActionDraft d = ActionDraft.of(id, ActionType.CREATE_ISSUE, "Title", null, "Body");
        return new ApprovalRow(id, UUID.randomUUID(), 7L, 2L, "o/r", false, ActionType.CREATE_ISSUE, d.title(), null,
                tampered ? d.body() + " (edited)" : d.body(), d.sha256(), status, decidedBy, Instant.now(),
                Instant.now(), Instant.now().plusSeconds(3600), false,
                Set.of(TaintLabel.UNTRUSTED_REPO_CONTENT, TaintLabel.INJECTION_SUSPECTED), Set.of(RiskFlag.MENTION));
    }

    private UUID stored(ApprovalRow row) {
        when(approvals.findForExecution(row.id())).thenReturn(Optional.of(row));
        return row.id();
    }

    @Test
    void onlyAHumanApprovedUnmodifiedPayloadMayExecute() {
        assertThat(OutboxWorker.refusal(row(ApprovalStatus.APPROVED, 7L, false))).isNull();

        assertThat(OutboxWorker.refusal(null)).isEqualTo(ActionErrorCode.APPROVAL_NOT_APPROVED);
        assertThat(OutboxWorker.refusal(row(ApprovalStatus.PENDING, null, false)))
                .isEqualTo(ActionErrorCode.APPROVAL_NOT_APPROVED);
        assertThat(OutboxWorker.refusal(row(ApprovalStatus.REJECTED, 7L, false)))
                .isEqualTo(ActionErrorCode.APPROVAL_NOT_APPROVED);
        assertThat(OutboxWorker.refusal(row(ApprovalStatus.EXPIRED, null, false)))
                .isEqualTo(ActionErrorCode.APPROVAL_NOT_APPROVED);
        assertThat(OutboxWorker.refusal(row(ApprovalStatus.APPROVED, null, false)))
                .isEqualTo(ActionErrorCode.APPROVAL_NOT_APPROVED);
        assertThat(OutboxWorker.refusal(row(ApprovalStatus.APPROVED, 7L, true)))
                .isEqualTo(ActionErrorCode.PAYLOAD_HASH_MISMATCH);
        // an unapproved row is reported as such even when its payload was also changed
        assertThat(OutboxWorker.refusal(row(ApprovalStatus.PENDING, null, true)))
                .isEqualTo(ActionErrorCode.APPROVAL_NOT_APPROVED);
    }

    @Test
    void aMissingApprovalIsFailedWithoutAGitHubCall() {
        UUID unknown = UUID.randomUUID();
        when(approvals.findForExecution(unknown)).thenReturn(Optional.empty());

        worker.process(new Claimed(1L, unknown, 1, 5, Instant.now(), TOKEN));

        verify(outbox).markFailed(1L, TOKEN, ActionErrorCode.APPROVAL_NOT_APPROVED);
        verify(github, never()).createIssue(anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void anApprovedRowWithoutADecidingHumanIsNeverPosted() {
        UUID id = stored(row(ApprovalStatus.APPROVED, null, false));

        worker.process(new Claimed(2L, id, 1, 5, Instant.now(), TOKEN));

        verify(outbox).markFailed(2L, TOKEN, ActionErrorCode.APPROVAL_NOT_APPROVED);
        verify(github, never()).createIssue(anyLong(), anyString(), anyString(), anyString());
        verify(github, never()).commentOnPullRequest(anyLong(), anyString(), anyInt(), anyString());
    }

    @Test
    void pendingAndRejectedApprovalsAreNeverPosted() {
        for (ApprovalStatus status : List.of(ApprovalStatus.PENDING, ApprovalStatus.REJECTED)) {
            UUID id = stored(row(status, status == ApprovalStatus.PENDING ? null : 7L, false));
            worker.process(new Claimed(3L, id, 1, 5, Instant.now(), TOKEN));
        }
        verify(github, never()).createIssue(anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void aChangedPayloadIsFailedAsAHashMismatchWithoutAGitHubCall() {
        UUID id = stored(row(ApprovalStatus.APPROVED, 7L, true));

        worker.process(new Claimed(4L, id, 1, 5, Instant.now(), TOKEN));

        verify(outbox).markFailed(4L, TOKEN, ActionErrorCode.PAYLOAD_HASH_MISMATCH);
        verify(github, never()).createIssue(anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void aValidHumanApprovedMatchingPayloadIsPostedOnce() {
        ApprovalRow approved = row(ApprovalStatus.APPROVED, 7L, false);
        UUID id = stored(approved);
        when(github.createIssue(7L, "o/r", "Title", approved.body()))
                .thenReturn(new GitHubActionClient.Created("42", URL + 42));

        worker.process(new Claimed(5L, id, 1, 5, Instant.now(), TOKEN));

        verify(github).createIssue(7L, "o/r", "Title", approved.body());
        verify(outbox).markDone(5L, TOKEN, "42", URL + 42);
    }
}
