package in.CodeSentinel.CodeSentinel_AI.agent;

import in.CodeSentinel.CodeSentinel_AI.agent.github.GitHubPrClient;
import in.CodeSentinel.CodeSentinel_AI.agent.tools.IndexedCodeSearch;
import in.CodeSentinel.CodeSentinel_AI.budget.RecordingLedger;
import in.CodeSentinel.CodeSentinel_AI.budget.TokenEstimates;
import org.springframework.ai.openai.OpenAiChatOptions;
import in.CodeSentinel.CodeSentinel_AI.rag.KeywordQueryBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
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
 * Part 10 Stage 2: the agent review loop under the per-run budget AND the shared daily budget (mocked ChatModel and
 * GitHub, in-memory ledger; no network, no cost).
 */
class AgentReviewerBudgetTest {

    private static final String HEAD = "a".repeat(40);
    private static final String BASE = "b".repeat(40);
    private static final UUID RUN = UUID.fromString("00000000-0000-0000-0000-0000000000d1");
    private static final String W = "worker-1";
    private static final String DIFF = String.join("\n",
            "diff --git a/src/A.java b/src/A.java", "--- a/src/A.java", "+++ b/src/A.java",
            "@@ -1,2 +1,3 @@", " class A {", "+  int x = 1 / 0;", " }", "");
    private static final String FINAL = """
            {"summary":"One bug.","findings":[
              {"file":"src/A.java","line":2,"severity":"HIGH","title":"Division by zero","explanation":"Always throws.","suggestion":"Remove it."}]}""";

    private final JsonMapper json = JsonMapper.builder().build();
    private final AtomicLong stepIds = new AtomicLong();
    private final List<Prompt> prompts = new ArrayList<>();
    private ChatModel chat;
    private GitHubPrClient github;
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
        github = mock(GitHubPrClient.class);
        runs = mock(AgentRunRepository.class);
        when(runs.findOwnedRepo(7L, 2L)).thenReturn(Optional.of(new AgentRunRepository.RepoRef(2L, "o/r", "READY", BASE)));
        when(runs.startStep(any(), anyLong(), anyString(), anyInt(), anyString(), anyMap()))
                .thenAnswer(i -> stepIds.incrementAndGet());
        when(runs.recordTaint(eq(RUN), eq(W), any())).thenReturn(true);
        when(runs.recordTokensUsed(eq(RUN), eq(W), anyInt())).thenReturn(true);
        when(github.getPullRequest(7L, "o/r", 3)).thenReturn(new GitHubPrClient.PullRequest(3, "open", HEAD, BASE, "main", 1));
        when(github.assertSnapshot(7L, "o/r", 3, HEAD, BASE)).thenReturn(new GitHubPrClient.PullRequest(3, "open", HEAD, BASE, "main", 1));
        when(github.listChangedFiles(eq(7L), eq("o/r"), any(), anyInt())).thenReturn(new GitHubPrClient.ChangedFiles(
                List.of(new GitHubPrClient.ChangedFile("src/A.java", "modified")), true, false));
        when(github.getDiff(7L, "o/r", 3, AgentReviewer.VALIDATION_DIFF_CHARS)).thenReturn(new GitHubPrClient.DiffText(DIFF, false));
        when(github.getFileAtCommit(7L, "o/r", "src/A.java", HEAD)).thenReturn("class A {\n  int x = 1 / 0;\n}\n");
    }

    private AgentReviewer reviewer(RecordingLedger ledger) {
        return new AgentReviewer(chat, github, runs, mock(IndexedCodeSearch.class), new KeywordQueryBuilder(), json,
                AgentProperties.defaults(), ledger);
    }

    private static AgentRunRepository.RunRow run(int maxSteps) {
        return new AgentRunRepository.RunRow(RUN, 7L, 2L, "Review PR #3 for bugs", 3, AgentRunStatus.RUNNING, maxSteps,
                0, null, null, null, null, Instant.now(), Instant.now(), null);
    }

    private static ChatResponse readFile(DefaultUsage usage) {
        AssistantMessage m = AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("c" + System.nanoTime(), "function", "readFile",
                        "{\"path\":\"src/A.java\"}"))).build();
        return new ChatResponse(List.of(new Generation(m)), ChatResponseMetadata.builder().usage(usage).build());
    }

    private static ChatResponse text(String text, DefaultUsage usage) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))),
                ChatResponseMetadata.builder().usage(usage).build());
    }

    private void respond(ChatResponse... responses) {
        when(chat.call(any(Prompt.class))).thenAnswer(inv -> {
            prompts.add(inv.getArgument(0));
            return responses[Math.min(prompts.size() - 1, responses.length - 1)];
        });
    }

    @Test
    void everyModelCallIsReservedFirstThenSettledAtActualUsageAndPersisted() {
        respond(readFile(new DefaultUsage(900, 40)), text(FINAL, new DefaultUsage(1200, 150)));
        RecordingLedger ledger = new RecordingLedger(200_000);

        AgentReviewer.Outcome out = reviewer(ledger).review(run(8), W, control);

        assertThat(out.status()).isEqualTo(AgentRunStatus.COMPLETED);
        assertThat(ledger.reservations).hasSize(2).allSatisfy(r -> assertThat(r.userId()).isEqualTo(7L));
        assertThat(ledger.purposes).containsOnly("agent-review");
        assertThat(ledger.settlements).extracting(RecordingLedger.Settlement::charged).containsExactly(940L, 1350L);
        assertThat(ledger.allSettledOnce()).isTrue();
        assertThat(ledger.used()).isEqualTo((long) out.totalTokens()).isEqualTo(2290L);   // daily == run spend, nothing lost
        // the run's spend is persisted after every call (crash recovery keeps it)
        InOrder order = inOrder(runs);
        order.verify(runs).recordTokensUsed(RUN, W, 940);
        order.verify(runs).recordTokensUsed(RUN, W, 2290);
    }

    @Test
    void anExhaustedDailyBudgetStopsTheRunBeforeTheCall() {
        respond(readFile(new DefaultUsage(900, 40)));
        RecordingLedger ledger = new RecordingLedger(1_000);            // less than one reservation

        AgentReviewer.Outcome out = reviewer(ledger).review(run(8), W, control);

        assertThat(out.status()).isEqualTo(AgentRunStatus.BUDGET_EXCEEDED);
        assertThat(out.errorCode()).isEqualTo(AgentErrorCode.DAILY_TOKEN_BUDGET_EXHAUSTED);
        assertThat(out.totalTokens()).isZero();
        verify(chat, never()).call(any(Prompt.class));
        assertThat(ledger.settlements).isEmpty();
    }

    @Test
    void theDailyBudgetIsCheckedBeforeEveryCallNotOnlyTheFirst() {
        // measure the two reservation sizes once with plenty of budget
        respond(readFile(new DefaultUsage(900, 40)), text(FINAL, new DefaultUsage(1200, 150)));
        RecordingLedger probe = new RecordingLedger(200_000);
        reviewer(probe).review(run(8), W, control);
        long first = probe.reservations.get(0).tokens();
        long second = probe.reservations.get(1).tokens();
        prompts.clear();

        // enough for the first call (and its refund), not for the second reservation
        RecordingLedger ledger = new RecordingLedger(Math.max(first, 940 + second - 1));
        AgentReviewer.Outcome out = reviewer(ledger).review(run(8), W, control);

        assertThat(out.status()).isEqualTo(AgentRunStatus.BUDGET_EXCEEDED);
        assertThat(out.errorCode()).isEqualTo(AgentErrorCode.DAILY_TOKEN_BUDGET_EXHAUSTED);
        assertThat(prompts).hasSize(1);                                   // the second call was never made
        assertThat(out.totalTokens()).isEqualTo(940);
        assertThat(ledger.used()).isEqualTo(940);
    }

    @Test
    void anUnavailableBudgetStoreFailsTheRunClosedWithoutACall() {
        respond(readFile(new DefaultUsage(900, 40)));
        RecordingLedger ledger = new RecordingLedger(200_000);
        ledger.unavailable = true;

        AgentReviewer.Outcome out = reviewer(ledger).review(run(8), W, control);

        assertThat(out.status()).isEqualTo(AgentRunStatus.FAILED);
        assertThat(out.errorCode()).isEqualTo(AgentErrorCode.TOKEN_BUDGET_UNAVAILABLE);
        verify(chat, never()).call(any(Prompt.class));
    }

    @Test
    void aFailedModelCallIsSettledAtTheFullReservation() {
        when(chat.call(any(Prompt.class))).thenThrow(new RuntimeException("HTTP 500"));
        RecordingLedger ledger = new RecordingLedger(200_000);

        AgentReviewer.Outcome out = reviewer(ledger).review(run(8), W, control);

        assertThat(out.status()).isEqualTo(AgentRunStatus.FAILED);
        assertThat(out.errorCode()).isEqualTo(AgentErrorCode.MODEL_FAILED);
        assertThat(ledger.settlements).singleElement()
                .satisfies(s -> assertThat(s.charged()).isEqualTo(s.reservation().tokens()));
        // Stage D: unknown usage charges the FULL daily reservation (the conservative upper bound), which is at
        // least what the run budget charged with its own, smaller estimate
        assertThat(ledger.used()).isEqualTo(ledger.reservations.get(0).tokens())
                .isGreaterThanOrEqualTo((long) out.totalTokens());
        assertThat(out.totalTokens()).isPositive();
        verify(runs).recordTokensUsed(RUN, W, out.totalTokens());
    }

    @Test
    void theDailyReservationIsTheUpperBoundOfExactlyWhatIsSent() {
        respond(readFile(new DefaultUsage(900, 40)), text(FINAL, new DefaultUsage(1200, 150)));
        RecordingLedger ledger = new RecordingLedger(200_000);

        reviewer(ledger).review(run(8), W, control);

        assertThat(prompts).hasSize(2);
        for (int i = 0; i < 2; i++) {
            Prompt sent = prompts.get(i);
            OpenAiChatOptions options = (OpenAiChatOptions) sent.getOptions();
            // answer-policy fix, Phase D item 1: the reviewer reserves its OWN per-call cap (1000), not the RAG 2500
            assertThat(options.getMaxCompletionTokens()).isEqualTo(AgentProperties.DEFAULT_MAX_OUTPUT_TOKENS_PER_CALL);
            long upper = TokenEstimates.upperBoundForCallbacks(sent.getInstructions(), options.getToolCallbacks(),
                    options.getMaxCompletionTokens());
            // messages with roles, tool calls and tool responses, the three tool definitions, the output cap
            assertThat(ledger.reservations.get(i).tokens()).as("call " + (i + 1)).isEqualTo(upper);
        }
        assertThat(((OpenAiChatOptions) prompts.get(0).getOptions()).getToolCallbacks()).hasSize(3);
        // the second request carries the tool call and its response, so it reserves more
        assertThat(ledger.reservations.get(1).tokens()).isGreaterThan(ledger.reservations.get(0).tokens());
        // reported usage settles each call; nothing exceeded its reservation
        assertThat(ledger.settlements).allSatisfy(s -> assertThat(s.charged()).isLessThanOrEqualTo(s.reservation().tokens()));
    }

    @Test
    void aRunNeverExceedsItsOwnBudgetEvenWithDailyBudgetLeft() {
        when(runs.findTokenBudget(RUN)).thenReturn(Optional.of(TokenBudget.MIN_RUN_BUDGET));
        respond(readFile(new DefaultUsage(2_500, 30)));                  // the model keeps asking for tools
        RecordingLedger ledger = new RecordingLedger(200_000);

        AgentReviewer.Outcome out = reviewer(ledger).review(run(8), W, control);

        assertThat(out.status()).isEqualTo(AgentRunStatus.BUDGET_EXCEEDED);
        assertThat(out.errorCode()).isEqualTo(AgentErrorCode.TOKEN_BUDGET_EXHAUSTED);
        assertThat(out.totalTokens()).isLessThanOrEqualTo(TokenBudget.MIN_RUN_BUDGET);
        assertThat(ledger.used()).isEqualTo((long) out.totalTokens());          // daily charged exactly what the run spent
        assertThat(ledger.allSettledOnce()).isTrue();
        // Stage D: the DAILY reservations are conservative upper bounds (larger than the run's own estimate, which
        // is what keeps the run inside its 8,000); each still covered what the call actually used
        assertThat(ledger.settlements).allSatisfy(s -> assertThat(s.charged()).isLessThanOrEqualTo(s.reservation().tokens()));
    }

    @Test
    void anUnreadableRunBudgetFailsWithoutAnyCall() {
        when(runs.findTokenBudget(RUN)).thenThrow(new IllegalStateException("db down"));
        RecordingLedger ledger = new RecordingLedger(200_000);

        AgentReviewer.Outcome out = reviewer(ledger).review(run(8), W, control);

        assertThat(out.status()).isEqualTo(AgentRunStatus.FAILED);
        assertThat(out.errorCode()).isEqualTo(AgentErrorCode.INTERNAL_ERROR);
        verify(chat, never()).call(any(Prompt.class));
        assertThat(ledger.reservations).isEmpty();
    }

    // ------------------------------------------------------------------ Part 10 Stage E.2: unaccounted request features

    @Test
    void everyReviewRequestDisablesReasoningReplayEvenAfterAReplyCarryingReasoning() {
        AssistantMessage withReasoning = AssistantMessage.builder().content("")
                .reasoning(ReasoningPart.of("private reasoning the budget never counted"))
                .properties(Map.of("reasoningContent", "private reasoning the budget never counted"))
                .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", "readFile",
                        "{\"path\":\"src/A.java\"}"))).build();
        respond(new ChatResponse(List.of(new Generation(withReasoning)),
                ChatResponseMetadata.builder().usage(new DefaultUsage(900, 40)).build()),
                text(FINAL, new DefaultUsage(1200, 150)));
        RecordingLedger ledger = new RecordingLedger(200_000);

        AgentReviewer.Outcome out = reviewer(ledger).review(run(8), W, control);

        assertThat(out.status()).isEqualTo(AgentRunStatus.COMPLETED);
        assertThat(prompts).hasSize(2).allSatisfy(p -> assertThat(((OpenAiChatOptions) p.getOptions())
                .getReplayReasoningContent()).as("replayReasoningContent").isFalse());
        // the second request does replay the reasoning-carrying reply; with replay FALSE Spring AI never sends it
        // (proved on the real OpenAiChatModel in RequestSerializationTest)
        assertThat(prompts.get(1).getInstructions()).anySatisfy(m -> assertThat(m).isInstanceOfSatisfying(
                AssistantMessage.class, a -> assertThat(a.getReasoning()).isNotEmpty()));
    }

    @Test
    void billableModelDefaultsFailTheRunClosedBeforeAnyReservationOrCall() {
        respond(readFile(new DefaultUsage(900, 40)));
        when(chat.getOptions()).thenReturn(OpenAiChatOptions.builder().n(2).build());
        RecordingLedger ledger = new RecordingLedger(200_000);

        AgentReviewer.Outcome out = reviewer(ledger).review(run(8), W, control);

        assertThat(out.status()).isEqualTo(AgentRunStatus.FAILED);
        assertThat(out.errorCode()).isEqualTo(AgentErrorCode.TOKEN_BUDGET_UNAVAILABLE);
        verify(chat, never()).call(any(Prompt.class));
        assertThat(ledger.reservations).isEmpty();
    }

    @Test
    void aReplayedToolCallWithExtraProviderFieldsIsRefusedBeforeTheNextCall() {
        AssistantMessage extra = AssistantMessage.builder().content("")
                .properties(Map.of("openai.tool_calls.additional_properties", Map.of("c1", "{\"signature\":\"abc\"}")))
                .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", "readFile",
                        "{\"path\":\"src/A.java\"}"))).build();
        respond(new ChatResponse(List.of(new Generation(extra)),
                ChatResponseMetadata.builder().usage(new DefaultUsage(900, 40)).build()),
                text(FINAL, new DefaultUsage(1200, 150)));
        RecordingLedger ledger = new RecordingLedger(200_000);

        AgentReviewer.Outcome out = reviewer(ledger).review(run(8), W, control);

        assertThat(out.status()).isEqualTo(AgentRunStatus.FAILED);
        assertThat(out.errorCode()).isEqualTo(AgentErrorCode.TOKEN_BUDGET_UNAVAILABLE);
        assertThat(prompts).hasSize(1);                          // the second call was never made
        assertThat(ledger.reservations).hasSize(1);              // only the first call reserved, and it settled
        assertThat(ledger.allSettledOnce()).isTrue();
    }
}
