package in.CodeSentinel.CodeSentinel_AI.action;

import in.CodeSentinel.CodeSentinel_AI.agent.AgentErrorCode;
import in.CodeSentinel.CodeSentinel_AI.agent.AgentProperties;
import in.CodeSentinel.CodeSentinel_AI.agent.AgentReviewer;
import in.CodeSentinel.CodeSentinel_AI.agent.AgentRunRepository;
import in.CodeSentinel.CodeSentinel_AI.agent.AgentRunStatus;
import in.CodeSentinel.CodeSentinel_AI.agent.review.ReviewReport;
import in.CodeSentinel.CodeSentinel_AI.budget.RecordingLedger;
import in.CodeSentinel.CodeSentinel_AI.budget.TokenEstimates;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Part 10 Stage 2: action drafting is charged to the owner's daily budget exactly like a review (reserve before the
 * call, settle at actual usage, persist the run's spend), and refused before the call when the budget is used up
 * or cannot be accounted. Mocked ChatModel and repositories; nothing is posted.
 */
class AgentActionDrafterBudgetTest {

    private static final UUID ACTION_RUN = UUID.fromString("00000000-0000-0000-0000-0000000000f1");
    private static final UUID SOURCE_RUN = UUID.fromString("00000000-0000-0000-0000-0000000000f2");
    private static final String W = "worker-1";

    private final JsonMapper json = JsonMapper.builder().build();
    private final AtomicLong stepIds = new AtomicLong(900);
    private ChatModel chat;
    private AgentRunRepository runs;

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
        when(runs.findSourceRunId(ACTION_RUN)).thenReturn(Optional.of(SOURCE_RUN));
        when(runs.findSourceRunId(SOURCE_RUN)).thenReturn(Optional.empty());
        when(runs.findOwnedRepo(7L, 2L)).thenReturn(Optional.of(new AgentRunRepository.RepoRef(2L, "o/r", "READY",
                "b".repeat(40))));
        when(runs.startStep(any(), anyLong(), anyString(), anyInt(), anyString(), anyMap()))
                .thenAnswer(i -> stepIds.incrementAndGet());
        when(runs.findTaintLabels(SOURCE_RUN, 7L)).thenReturn(Set.of());
        when(runs.recordTaint(eq(ACTION_RUN), eq(W), any())).thenReturn(true);
        when(runs.recordTokensUsed(eq(ACTION_RUN), eq(W), anyInt())).thenReturn(true);
        ReviewReport report = new ReviewReport("One bug.", List.of(new ReviewReport.ValidatedFinding("src/A.java", 2,
                ReviewReport.Scope.LINE, ReviewReport.Severity.HIGH, "Division by zero", "Line 2 divides by zero.",
                "Guard the divisor.")), new ReviewReport.Validation(1, 1, Map.of(), false));
        when(runs.findRun(SOURCE_RUN, 7L)).thenReturn(Optional.of(new AgentRunRepository.RunRow(SOURCE_RUN, 7L, 2L,
                "Review PR #3", 3, AgentRunStatus.COMPLETED, 8, 3, 100, "m", json.writeValueAsString(report), null,
                Instant.now(), Instant.now(), Instant.now())));
        AssistantMessage m = AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall(
                "c1", "function", "createIssue", "{\"title\":\"Division by zero in A\",\"body\":\"Line 2 divides by zero.\"}")))
                .build();
        when(chat.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(m)),
                ChatResponseMetadata.builder().usage(new DefaultUsage(500, 40)).build()));
    }

    private AgentActionDrafter drafter(RecordingLedger ledger) {
        return new AgentActionDrafter(chat, runs, mock(ApprovalService.class), json, AgentProperties.defaults(),
                ActionProperties.defaults(), ledger);
    }

    private static AgentRunRepository.RunRow actionRun() {
        return new AgentRunRepository.RunRow(ACTION_RUN, 7L, 2L, "Open an issue for the HIGH finding", 3,
                AgentRunStatus.RUNNING, 2, 0, null, null, null, null, Instant.now(), Instant.now(), null);
    }

    @Test
    void draftingUsageIsChargedToTheDailyBudgetAndPersisted() {
        RecordingLedger ledger = new RecordingLedger(200_000);

        AgentActionDrafter.Result result = drafter(ledger).draft(actionRun(), SOURCE_RUN, W, control);

        assertThat(result.outcome().status()).isEqualTo(AgentRunStatus.WAITING_APPROVAL);
        assertThat(ledger.reservations).singleElement().satisfies(r -> assertThat(r.userId()).isEqualTo(7L));
        assertThat(ledger.purposes).containsExactly("action-draft");
        assertThat(ledger.settlements).singleElement().satisfies(s -> assertThat(s.charged()).isEqualTo(540));
        assertThat(ledger.used()).isEqualTo(540L).isEqualTo((long) result.outcome().totalTokens());
        verify(runs).recordTokensUsed(ACTION_RUN, W, 540);

        // Stage D: the reservation was the conservative upper bound of exactly what was sent (messages with roles,
        // the two proposal tool definitions, the output cap)
        ArgumentCaptor<Prompt> sent = ArgumentCaptor.forClass(Prompt.class);
        verify(chat).call(sent.capture());
        OpenAiChatOptions options = (OpenAiChatOptions) sent.getValue().getOptions();
        assertThat(options.getToolCallbacks()).hasSize(2);
        assertThat(ledger.reservations.get(0).tokens()).isEqualTo(TokenEstimates.upperBoundForCallbacks(
                sent.getValue().getInstructions(), options.getToolCallbacks(), options.getMaxCompletionTokens()));
    }

    @Test
    void anExhaustedDailyBudgetStopsDraftingBeforeTheCall() {
        RecordingLedger ledger = new RecordingLedger(1_000);

        AgentActionDrafter.Result result = drafter(ledger).draft(actionRun(), SOURCE_RUN, W, control);

        assertThat(result.outcome().status()).isEqualTo(AgentRunStatus.BUDGET_EXCEEDED);
        assertThat(result.outcome().errorCode()).isEqualTo(AgentErrorCode.DAILY_TOKEN_BUDGET_EXHAUSTED);
        assertThat(result.draft()).isNull();
        verify(chat, never()).call(any(Prompt.class));
    }

    @Test
    void anUnavailableBudgetStoreFailsDraftingClosed() {
        RecordingLedger ledger = new RecordingLedger(200_000);
        ledger.unavailable = true;

        AgentActionDrafter.Result result = drafter(ledger).draft(actionRun(), SOURCE_RUN, W, control);

        assertThat(result.outcome().status()).isEqualTo(AgentRunStatus.FAILED);
        assertThat(result.outcome().errorCode()).isEqualTo(AgentErrorCode.TOKEN_BUDGET_UNAVAILABLE);
        verify(chat, never()).call(any(Prompt.class));
    }

    // ------------------------------------------------------------------ budget inheritance (Stage 2 audit, issue 1)

    /** A proposal the tool rejects (blank body), reporting heavy usage, so the drafter needs a second call. */
    private void rejectedProposalUsing(int promptTokens) {
        AssistantMessage m = AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall(
                "c1", "function", "createIssue", "{\"title\":\"Division by zero in A\",\"body\":\"\"}"))).build();
        when(chat.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(m)),
                ChatResponseMetadata.builder().usage(new DefaultUsage(promptTokens, 40)).build()));
    }

    @Test
    void anInheritedBudgetCapsTheDraftingRunAndBothOnTheDefaultKeepTheConfiguredBudget() {
        rejectedProposalUsing(7_500);

        // source review and action run both 8,000: the second call cannot fit the remaining 460 tokens
        when(runs.findTokenBudget(SOURCE_RUN)).thenReturn(Optional.of(8_000));
        when(runs.findTokenBudget(ACTION_RUN)).thenReturn(Optional.of(8_000));
        AgentActionDrafter.Result capped = drafter(new RecordingLedger(200_000)).draft(actionRun(), SOURCE_RUN, W, control);
        assertThat(capped.outcome().status()).isEqualTo(AgentRunStatus.BUDGET_EXCEEDED);
        assertThat(capped.outcome().errorCode()).isEqualTo(AgentErrorCode.TOKEN_BUDGET_EXHAUSTED);
        assertThat(capped.outcome().totalTokens()).isEqualTo(7_540).isLessThanOrEqualTo(8_000);
        verify(chat, times(1)).call(any(Prompt.class));

        // both on the configured default (NULL): the same drafting makes its second call
        when(runs.findTokenBudget(SOURCE_RUN)).thenReturn(Optional.empty());
        when(runs.findTokenBudget(ACTION_RUN)).thenReturn(Optional.empty());
        AgentActionDrafter.Result dflt = drafter(new RecordingLedger(200_000)).draft(actionRun(), SOURCE_RUN, W, control);
        assertThat(dflt.outcome().errorCode()).isNotEqualTo(AgentErrorCode.TOKEN_BUDGET_EXHAUSTED)
                .isNotEqualTo(AgentErrorCode.TOKEN_BUDGET_NOT_INHERITED);
        verify(chat, times(3)).call(any(Prompt.class));            // 1 (capped run) + 2 (default run)
    }

    @Test
    void aBudgetThatWasNotInheritedExactlyFailsClosedBeforeAnyModelCall() {
        int[][] mismatches = {
                {8_000, -1},        // source has a budget, the action run has none: never fall back to the default
                {8_000, 9_000},     // a different value
                {-1, 8_000},        // the action run has a budget its source never had
        };
        for (int[] m : mismatches) {
            when(runs.findTokenBudget(SOURCE_RUN)).thenReturn(m[0] < 0 ? Optional.empty() : Optional.of(m[0]));
            when(runs.findTokenBudget(ACTION_RUN)).thenReturn(m[1] < 0 ? Optional.empty() : Optional.of(m[1]));
            RecordingLedger ledger = new RecordingLedger(200_000);

            AgentActionDrafter.Result result = drafter(ledger).draft(actionRun(), SOURCE_RUN, W, control);

            assertThat(result.outcome().status()).as(m[0] + "/" + m[1]).isEqualTo(AgentRunStatus.FAILED);
            assertThat(result.outcome().errorCode()).isEqualTo(AgentErrorCode.TOKEN_BUDGET_NOT_INHERITED);
            assertThat(result.draft()).isNull();
            assertThat(result.outcome().totalTokens()).isZero();
            assertThat(ledger.reservations).isEmpty();             // nothing reserved, nothing charged
        }
        verify(chat, never()).call(any(Prompt.class));
        verify(runs, never()).recordTaint(any(), any(), any());    // stopped before drafting began
    }

    @Test
    void aFailedDraftingCallIsSettledAtTheFullReservation() {
        when(chat.call(any(Prompt.class))).thenThrow(new RuntimeException("HTTP 500"));
        RecordingLedger ledger = new RecordingLedger(200_000);

        AgentActionDrafter.Result result = drafter(ledger).draft(actionRun(), SOURCE_RUN, W, control);

        assertThat(result.outcome().errorCode()).isEqualTo(AgentErrorCode.MODEL_FAILED);
        assertThat(ledger.settlements).singleElement()
                .satisfies(s -> assertThat(s.charged()).isEqualTo(s.reservation().tokens()));
        // Stage D: unknown usage charges the FULL daily reservation (the conservative upper bound), which is at
        // least what the run budget charged with its own, smaller estimate
        assertThat(ledger.used()).isEqualTo(ledger.reservations.get(0).tokens())
                .isGreaterThanOrEqualTo((long) result.outcome().totalTokens());
    }

    // ------------------------------------------------------------------ Part 10 Stage E.2: unaccounted request features

    @Test
    void everyDraftingRequestDisablesReasoningReplayEvenAfterAReplyCarryingReasoning() {
        AssistantMessage rejected = AssistantMessage.builder().content("")
                .reasoning(ReasoningPart.of("private reasoning the budget never counted"))
                .toolCalls(List.of(new AssistantMessage.ToolCall("c0", "function", "createIssue",
                        "{\"title\":\"Division by zero in A\",\"body\":\"\"}"))).build();
        AssistantMessage valid = AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall(
                "c1", "function", "createIssue",
                "{\"title\":\"Division by zero in A\",\"body\":\"Line 2 divides by zero.\"}"))).build();
        when(chat.call(any(Prompt.class))).thenReturn(
                new ChatResponse(List.of(new Generation(rejected)),
                        ChatResponseMetadata.builder().usage(new DefaultUsage(500, 40)).build()),
                new ChatResponse(List.of(new Generation(valid)),
                        ChatResponseMetadata.builder().usage(new DefaultUsage(600, 40)).build()));
        RecordingLedger ledger = new RecordingLedger(200_000);

        AgentActionDrafter.Result result = drafter(ledger).draft(actionRun(), SOURCE_RUN, W, control);

        assertThat(result.outcome().status()).isEqualTo(AgentRunStatus.WAITING_APPROVAL);
        ArgumentCaptor<Prompt> sent = ArgumentCaptor.forClass(Prompt.class);
        verify(chat, times(2)).call(sent.capture());
        assertThat(sent.getAllValues()).allSatisfy(p -> assertThat(((OpenAiChatOptions) p.getOptions())
                .getReplayReasoningContent()).as("replayReasoningContent").isFalse());
        // the retry replays the reasoning-carrying reply; with replay FALSE Spring AI never sends the reasoning
        assertThat(sent.getAllValues().get(1).getInstructions()).anySatisfy(m -> assertThat(m).isInstanceOfSatisfying(
                AssistantMessage.class, a -> assertThat(a.getReasoning()).isNotEmpty()));
    }

    @Test
    void billableModelDefaultsFailDraftingClosedBeforeAnyReservationOrCall() {
        when(chat.getOptions()).thenReturn(OpenAiChatOptions.builder()
                .responseFormat(OpenAiChatModel.ResponseFormat.builder()
                        .type(OpenAiChatModel.ResponseFormat.Type.JSON_OBJECT).build())
                .build());
        RecordingLedger ledger = new RecordingLedger(200_000);

        AgentActionDrafter.Result result = drafter(ledger).draft(actionRun(), SOURCE_RUN, W, control);

        assertThat(result.outcome().status()).isEqualTo(AgentRunStatus.FAILED);
        assertThat(result.outcome().errorCode()).isEqualTo(AgentErrorCode.TOKEN_BUDGET_UNAVAILABLE);
        assertThat(result.draft()).isNull();
        verify(chat, never()).call(any(Prompt.class));
        assertThat(ledger.reservations).isEmpty();
    }
}
