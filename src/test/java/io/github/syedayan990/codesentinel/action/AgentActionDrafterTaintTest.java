package io.github.syedayan990.codesentinel.action;

import io.github.syedayan990.codesentinel.agent.AgentErrorCode;
import io.github.syedayan990.codesentinel.agent.AgentProperties;
import io.github.syedayan990.codesentinel.agent.AgentReviewer;
import io.github.syedayan990.codesentinel.agent.AgentRunRepository;
import io.github.syedayan990.codesentinel.agent.AgentRunStatus;
import io.github.syedayan990.codesentinel.agent.review.ReviewReport;
import io.github.syedayan990.codesentinel.guard.SecretScanner;
import io.github.syedayan990.codesentinel.guard.TaintLabel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.dao.DataAccessResourceFailureException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The action drafter inherits the source review's taint, always adds UNTRUSTED_REPO_CONTENT,
 * cleans every finding before the model sees it, stores the action run's taint before the first model call and
 * stops when that fails. Mocked ChatModel and repositories; nothing is posted; fake credentials.
 */
class AgentActionDrafterTaintTest {

    private static final UUID ACTION_RUN = UUID.fromString("00000000-0000-0000-0000-0000000000e1");
    private static final UUID SOURCE_RUN = UUID.fromString("00000000-0000-0000-0000-0000000000e2");
    private static final String W = "worker-1";
    private static final String FAKE_TOKEN = "ghp_" + "a1B2c3D4e5".repeat(4);

    private final JsonMapper json = JsonMapper.builder().build();
    private final AtomicLong stepIds = new AtomicLong(900);
    private ChatModel chat;
    private AgentRunRepository runs;
    private ApprovalService approvals;
    private AgentActionDrafter drafter;

    private final AgentReviewer.RunControl control = new AgentReviewer.RunControl() {
        @Override
        public boolean ownershipLost() {
            return false;
        }

        @Override
        public boolean stopRequested() {
            return false;
        }
    };

    @BeforeEach
    void setUp() {
        chat = mock(ChatModel.class);
        runs = mock(AgentRunRepository.class);
        approvals = mock(ApprovalService.class);
        drafter = new AgentActionDrafter(chat, runs, approvals, json, AgentProperties.defaults(),
                ActionProperties.defaults());

        when(runs.findSourceRunId(ACTION_RUN)).thenReturn(Optional.of(SOURCE_RUN));
        when(runs.findSourceRunId(SOURCE_RUN)).thenReturn(Optional.empty());
        when(runs.findOwnedRepo(7L, 2L)).thenReturn(Optional.of(new AgentRunRepository.RepoRef(2L, "o/r", "READY",
                "b".repeat(40))));
        when(runs.startStep(any(), anyLong(), anyString(), anyInt(), anyString(), anyMap()))
                .thenAnswer(i -> stepIds.incrementAndGet());
        when(chat.call(any(Prompt.class))).thenReturn(createIssueCall());
        source("Division by zero", "Line 2 divides by zero.", "Guard the divisor.");
    }

    private void source(String title, String explanation, String suggestion) {
        ReviewReport report = new ReviewReport("One bug.", List.of(new ReviewReport.ValidatedFinding("src/A.java", 2,
                ReviewReport.Scope.LINE, ReviewReport.Severity.HIGH, title, explanation, suggestion)),
                new ReviewReport.Validation(1, 1, Map.of(), false));
        when(runs.findRun(SOURCE_RUN, 7L)).thenReturn(Optional.of(new AgentRunRepository.RunRow(SOURCE_RUN, 7L, 2L,
                "Review PR #3", 3, AgentRunStatus.COMPLETED, 8, 3, 100, "m", json.writeValueAsString(report), null,
                Instant.now(), Instant.now(), Instant.now())));
    }

    private static AgentRunRepository.RunRow actionRun() {
        return new AgentRunRepository.RunRow(ACTION_RUN, 7L, 2L, "Open an issue for the HIGH finding", 3,
                AgentRunStatus.RUNNING, 2, 0, null, null, null, null, Instant.now(), Instant.now(), null);
    }

    private static ChatResponse createIssueCall() {
        AssistantMessage m = AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall(
                "c1", "function", "createIssue", "{\"title\":\"Division by zero in A\",\"body\":\"Line 2 divides by zero.\"}")))
                .build();
        return new ChatResponse(List.of(new Generation(m)),
                ChatResponseMetadata.builder().usage(new DefaultUsage(500, 40)).build());
    }

    private String userPrompt() {
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(chat).call(prompt.capture());
        StringBuilder sb = new StringBuilder();
        for (Message m : prompt.getValue().getInstructions()) {
            sb.append(m.getText()).append('\n');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ taint

    @Test
    void theActionInheritsTheSourceTaintAndAlwaysCarriesUntrustedRepoContent() {
        when(runs.findTaintLabels(SOURCE_RUN, 7L)).thenReturn(Set.of(TaintLabel.INJECTION_SUSPECTED));
        when(runs.recordTaint(eq(ACTION_RUN), eq(W), any())).thenReturn(true);

        AgentActionDrafter.Result result = drafter.draft(actionRun(), SOURCE_RUN, W, control);

        assertThat(result.outcome().status()).isEqualTo(AgentRunStatus.WAITING_APPROVAL);
        assertThat(result.draft()).isNotNull();
        assertThat(result.taint()).containsExactly(TaintLabel.UNTRUSTED_REPO_CONTENT, TaintLabel.INJECTION_SUSPECTED);
        verify(runs).recordTaint(ACTION_RUN, W,
                EnumSet.of(TaintLabel.UNTRUSTED_REPO_CONTENT, TaintLabel.INJECTION_SUSPECTED));
    }

    @Test
    void aCleanSourceStillStartsWithUntrustedRepoContent() {
        when(runs.findTaintLabels(SOURCE_RUN, 7L)).thenReturn(Set.of());
        when(runs.recordTaint(eq(ACTION_RUN), eq(W), any())).thenReturn(true);

        AgentActionDrafter.Result result = drafter.draft(actionRun(), SOURCE_RUN, W, control);

        assertThat(result.taint()).containsExactly(TaintLabel.UNTRUSTED_REPO_CONTENT);
        verify(runs).recordTaint(ACTION_RUN, W, EnumSet.of(TaintLabel.UNTRUSTED_REPO_CONTENT));
    }

    @Test
    void theTaintIsStoredBeforeTheFirstModelCall() {
        when(runs.findTaintLabels(SOURCE_RUN, 7L)).thenReturn(Set.of());
        when(runs.recordTaint(eq(ACTION_RUN), eq(W), any())).thenReturn(true);

        drafter.draft(actionRun(), SOURCE_RUN, W, control);

        InOrder order = inOrder(runs, chat);
        order.verify(runs).findTaintLabels(SOURCE_RUN, 7L);
        order.verify(runs).recordTaint(eq(ACTION_RUN), eq(W), any());
        order.verify(chat).call(any(Prompt.class));
    }

    @Test
    void findingsAreCleanedBeforeTheyEnterThePromptAndTheirTaintIsKept() {
        source("Leaked token " + FAKE_TOKEN, "The key​ is committed.", "Rotate it.");
        when(runs.findTaintLabels(SOURCE_RUN, 7L)).thenReturn(Set.of());
        when(runs.recordTaint(eq(ACTION_RUN), eq(W), any())).thenReturn(true);

        AgentActionDrafter.Result result = drafter.draft(actionRun(), SOURCE_RUN, W, control);

        String prompt = userPrompt();
        assertThat(prompt).doesNotContain(FAKE_TOKEN).doesNotContain("​").contains(SecretScanner.MASK);
        assertThat(result.taint()).contains(TaintLabel.UNTRUSTED_REPO_CONTENT, TaintLabel.SECRET_MASKED,
                TaintLabel.HIDDEN_TEXT);
        verify(runs).recordTaint(ACTION_RUN, W, EnumSet.of(TaintLabel.UNTRUSTED_REPO_CONTENT,
                TaintLabel.SECRET_MASKED, TaintLabel.HIDDEN_TEXT));
    }

    @Test
    void lostOwnershipWhileStoringTheTaintStopsDraftingBeforeTheModelIsCalled() {
        when(runs.findTaintLabels(SOURCE_RUN, 7L)).thenReturn(Set.of());
        when(runs.recordTaint(eq(ACTION_RUN), eq(W), any())).thenReturn(false);

        AgentActionDrafter.Result result = drafter.draft(actionRun(), SOURCE_RUN, W, control);

        assertThat(result.outcome().ownershipLost()).isTrue();
        assertThat(result.outcome().errorCode()).isEqualTo(AgentErrorCode.WORKER_LOST);
        assertThat(result.draft()).isNull();
        verify(chat, never()).call(any(Prompt.class));
    }

    @Test
    void aDatabaseFailureWhileStoringTheTaintFailsTheRunBeforeTheModelIsCalled() {
        when(runs.findTaintLabels(SOURCE_RUN, 7L)).thenReturn(Set.of());
        when(runs.recordTaint(eq(ACTION_RUN), eq(W), any()))
                .thenThrow(new DataAccessResourceFailureException("connection refused"));

        AgentActionDrafter.Result result = drafter.draft(actionRun(), SOURCE_RUN, W, control);

        assertThat(result.outcome().status()).isEqualTo(AgentRunStatus.FAILED);
        assertThat(result.outcome().errorCode()).isEqualTo(AgentErrorCode.INTERNAL_ERROR);
        assertThat(result.outcome().ownershipLost()).isFalse();
        assertThat(result.draft()).isNull();
        verify(chat, never()).call(any(Prompt.class));
    }

    @Test
    void anUnreadableSourceTaintFailsClosed() {
        when(runs.findTaintLabels(SOURCE_RUN, 7L)).thenThrow(new IllegalStateException("unknown label"));

        AgentActionDrafter.Result result = drafter.draft(actionRun(), SOURCE_RUN, W, control);

        assertThat(result.outcome().status()).isEqualTo(AgentRunStatus.FAILED);
        assertThat(result.draft()).isNull();
        verify(runs, never()).recordTaint(any(), anyString(), any());
        verify(chat, never()).call(any(Prompt.class));
    }

    // ------------------------------------------------------------------ Result invariants

    @Test
    void resultInvariantsHold() {
        ActionDraft draft = ActionDraft.of(UUID.randomUUID(), ActionType.CREATE_ISSUE, "T", null, "B");
        AgentReviewer.Outcome waiting = new AgentReviewer.Outcome(AgentRunStatus.WAITING_APPROVAL, 1, null, null, false);
        AgentReviewer.Outcome failed = new AgentReviewer.Outcome(AgentRunStatus.FAILED, 1, null,
                AgentErrorCode.INTERNAL_ERROR, false);

        // a draft exists if and only if the outcome is WAITING_APPROVAL
        assertThatThrownBy(() -> new AgentActionDrafter.Result(waiting, null, Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AgentActionDrafter.Result(failed, draft,
                Set.of(TaintLabel.UNTRUSTED_REPO_CONTENT))).isInstanceOf(IllegalArgumentException.class);
        // a draft always carries UNTRUSTED_REPO_CONTENT; taint is never null
        assertThatThrownBy(() -> new AgentActionDrafter.Result(waiting, draft, Set.of(TaintLabel.INJECTION_SUSPECTED)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AgentActionDrafter.Result(failed, null, null))
                .isInstanceOf(NullPointerException.class);

        // the snapshot is immutable and independent of the caller's set
        EnumSet<TaintLabel> input = EnumSet.of(TaintLabel.UNTRUSTED_REPO_CONTENT);
        AgentActionDrafter.Result ok = new AgentActionDrafter.Result(waiting, draft, input);
        input.add(TaintLabel.HIDDEN_TEXT);
        assertThat(ok.taint()).containsExactly(TaintLabel.UNTRUSTED_REPO_CONTENT);
        assertThatThrownBy(() -> ok.taint().add(TaintLabel.HIDDEN_TEXT))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(new AgentActionDrafter.Result(failed, null, Set.of()).taint()).isEmpty();
    }

    @Test
    void onlyAWaitingResultWithADraftCanBeOpenedAndItsTaintIsPassedOn() {
        ActionDraft draft = ActionDraft.of(UUID.randomUUID(), ActionType.CREATE_ISSUE, "T", null, "B");
        AgentActionDrafter.Result waiting = new AgentActionDrafter.Result(
                new AgentReviewer.Outcome(AgentRunStatus.WAITING_APPROVAL, 1, null, null, false), draft,
                Set.of(TaintLabel.UNTRUSTED_REPO_CONTENT, TaintLabel.SECRET_MASKED));
        AgentActionDrafter.Result failed = new AgentActionDrafter.Result(
                new AgentReviewer.Outcome(AgentRunStatus.FAILED, 1, null, AgentErrorCode.INTERNAL_ERROR, false), null,
                Set.of());
        when(approvals.openForRun(any(), anyLong(), anyLong(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(true);

        assertThatThrownBy(() -> drafter.open(actionRun(), W, 1, failed)).isInstanceOf(IllegalArgumentException.class);
        assertThat(drafter.open(actionRun(), W, 1, waiting)).isTrue();

        verify(approvals).openForRun(ACTION_RUN, 7L, 2L, "o/r", W, 1, draft,
                Set.of(TaintLabel.UNTRUSTED_REPO_CONTENT, TaintLabel.SECRET_MASKED));
    }
}
