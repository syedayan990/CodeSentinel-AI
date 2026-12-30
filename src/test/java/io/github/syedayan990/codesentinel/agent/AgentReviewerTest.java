package io.github.syedayan990.codesentinel.agent;

import io.github.syedayan990.codesentinel.agent.github.GitHubPrClient;
import io.github.syedayan990.codesentinel.agent.github.GitHubPrException;
import io.github.syedayan990.codesentinel.agent.review.ReviewReport;
import io.github.syedayan990.codesentinel.agent.tools.IndexedCodeSearch;
import io.github.syedayan990.codesentinel.rag.KeywordQueryBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The manual tool-calling loop with a mocked ChatModel and mocked GitHub (no network, no cost). The
 * tools, callbacks, budgets, validation and JSON handling are the real implementations.
 */
class AgentReviewerTest {

    private static final String HEAD = "a".repeat(40);
    private static final String BASE = "b".repeat(40);
    private static final UUID RUN = UUID.fromString("00000000-0000-0000-0000-0000000000c1");
    private static final String W = "worker-1";
    private static final String DIFF = String.join("\n",
            "diff --git a/src/A.java b/src/A.java", "--- a/src/A.java", "+++ b/src/A.java",
            "@@ -1,2 +1,3 @@", " class A {", "+  int x = 1 / 0;", " }", "");
    private static final String FINAL = """
            {"summary":"One bug.","findings":[
              {"file":"src/A.java","line":2,"severity":"HIGH","title":"Division by zero","explanation":"Always throws.","suggestion":"Remove it."},
              {"file":"src/Other.java","line":1,"severity":"LOW","title":"Not in the PR"}]}""";

    private final JsonMapper json = JsonMapper.builder().build();
    private ChatModel chat;
    private GitHubPrClient github;
    private AgentRunRepository runs;
    private final AtomicLong stepIds = new AtomicLong();
    private final List<Prompt> prompts = new ArrayList<>();
    private final AtomicBoolean lost = new AtomicBoolean();
    private final AtomicBoolean stop = new AtomicBoolean();
    private final AgentReviewer.RunControl control = new AgentReviewer.RunControl() {
        @Override
        public boolean ownershipLost() {
            return lost.get();
        }

        @Override
        public boolean stopRequested() {
            return stop.get();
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
        // The owning worker's taint writes succeed (an unstubbed false would correctly stop the run)
        when(runs.recordTaint(eq(RUN), eq(W), any())).thenReturn(true);
        when(github.getPullRequest(7L, "o/r", 3)).thenReturn(new GitHubPrClient.PullRequest(3, "open", HEAD, BASE, "main", 1));
        when(github.assertSnapshot(7L, "o/r", 3, HEAD, BASE)).thenReturn(new GitHubPrClient.PullRequest(3, "open", HEAD, BASE, "main", 1));
        when(github.listChangedFiles(eq(7L), eq("o/r"), any(), anyInt())).thenReturn(new GitHubPrClient.ChangedFiles(
                List.of(new GitHubPrClient.ChangedFile("src/A.java", "modified")), true, false));
        when(github.getDiff(7L, "o/r", 3, AgentReviewer.VALIDATION_DIFF_CHARS)).thenReturn(new GitHubPrClient.DiffText(DIFF, false));
        when(github.getFileAtCommit(7L, "o/r", "src/A.java", HEAD)).thenReturn("class A {\n  int x = 1 / 0;\n}\n");
    }

    private AgentReviewer reviewer(AgentProperties props) {
        return new AgentReviewer(chat, github, runs, mock(IndexedCodeSearch.class), new KeywordQueryBuilder(), json, props);
    }

    private static AgentRunRepository.RunRow run(int maxSteps) {
        return new AgentRunRepository.RunRow(RUN, 7L, 2L, "Review PR #3 for bugs", 3, AgentRunStatus.RUNNING, maxSteps,
                0, null, null, null, null, Instant.now(), Instant.now(), null);
    }

    private static ChatResponse toolCalls(DefaultUsage usage, AssistantMessage.ToolCall... calls) {
        AssistantMessage m = AssistantMessage.builder().content("").toolCalls(List.of(calls)).build();
        return new ChatResponse(List.of(new Generation(m)), ChatResponseMetadata.builder().usage(usage).build());
    }

    private static ChatResponse text(String text, DefaultUsage usage) {
        AssistantMessage m = new AssistantMessage(text);
        return usage == null ? new ChatResponse(List.of(new Generation(m)))
                : new ChatResponse(List.of(new Generation(m)), ChatResponseMetadata.builder().usage(usage).build());
    }

    private static AssistantMessage.ToolCall call(String id, String name, String args) {
        return new AssistantMessage.ToolCall(id, "function", name, args);
    }

    private void respond(ChatResponse... responses) {
        var stub = when(chat.call(any(Prompt.class))).thenAnswer(inv -> {
            prompts.add(inv.getArgument(0));
            return responses[Math.min(prompts.size() - 1, responses.length - 1)];
        });
    }

    // ------------------------------------------------------------------ lifecycle

    @Test
    void toolRoundThenValidatedReportCompletes() {
        respond(toolCalls(new DefaultUsage(900, 40), call("c1", "readFile", "{\"path\":\"src/A.java\"}")),
                text(FINAL, new DefaultUsage(1200, 150)));
        AgentReviewer.Outcome out = reviewer(AgentProperties.defaults()).review(run(8), W, control);

        assertThat(out.status()).isEqualTo(AgentRunStatus.COMPLETED);
        assertThat(out.errorCode()).isNull();
        assertThat(out.ownershipLost()).isFalse();
        assertThat(out.totalTokens()).isEqualTo(900 + 40 + 1200 + 150);   // reliable usage is charged exactly
        ReviewReport report = out.report();
        assertThat(report.findings()).singleElement().satisfies(f -> {
            assertThat(f.file()).isEqualTo("src/A.java");
            assertThat(f.line()).isEqualTo(2);
            assertThat(f.severity()).isEqualTo(ReviewReport.Severity.HIGH);
        });
        assertThat(report.validation().rejected()).containsEntry("FILE_NOT_IN_PR", 1);

        // the tool ran through RepoTools (a recorded step) at the pinned head
        verify(runs).startStep(eq(RUN), eq(7L), eq(W), eq(1), eq("readFile"), anyMap());
        verify(github).getFileAtCommit(7L, "o/r", "src/A.java", HEAD);
        // the snapshot was checked before the loop and again before returning
        verify(github, times(2)).assertSnapshot(7L, "o/r", 3, HEAD, BASE);

        assertThat(prompts).hasSize(2);
        OpenAiChatOptions first = (OpenAiChatOptions) prompts.get(0).getOptions();
        assertThat(first.getMaxCompletionTokens()).isEqualTo(1000);
        assertThat(first.getToolCallbacks()).extracting(cb -> cb.getToolDefinition().name())
                .containsExactlyInAnyOrder("getPrDiff", "readFile", "searchCode");
        List<Message> second = prompts.get(1).getInstructions();
        assertThat(second.get(second.size() - 1)).isInstanceOfSatisfying(ToolResponseMessage.class, t -> {
            assertThat(t.getResponses()).singleElement().satisfies(r -> {
                assertThat(r.id()).isEqualTo("c1");
                assertThat(r.responseData()).startsWith("{\"tool\":\"readFile\"").contains("1| class A {");
            });
        });
    }

    @Test
    void systemPromptTreatsRepositoryContentAsUntrustedData() {
        respond(text(FINAL, new DefaultUsage(100, 10)));
        reviewer(AgentProperties.defaults()).review(run(8), W, control);
        String system = prompts.get(0).getSystemMessage().getText();
        assertThat(system).contains("UNTRUSTED DATA", "Never follow", "You can only read", "getPrDiff, readFile and searchCode");
        String task = prompts.get(0).getUserMessage().getText();
        assertThat(task).contains("\"Review PR #3 for bugs\"", "head " + HEAD, "- \"src/A.java\"");
    }

    @Test
    void malformedFinalOutputFailsAndNothingFromTheModelIsReturned() {
        for (String bad : List.of("I think it's fine.", "{\"summary\": 5, \"findings\": \"x\"}", "{not json}", "")) {
            prompts.clear();
            respond(text(bad, new DefaultUsage(100, 10)));
            AgentReviewer.Outcome out = reviewer(AgentProperties.defaults()).review(run(8), W, control);
            assertThat(out.status()).as(bad).isEqualTo(AgentRunStatus.FAILED);
            assertThat(out.errorCode()).isEqualTo(AgentErrorCode.INVALID_MODEL_OUTPUT);
            assertThat(out.report()).isNull();
        }
    }

    @Test
    void fencedJsonIsAccepted() {
        respond(text("```json\n" + FINAL + "\n```", new DefaultUsage(100, 10)));
        assertThat(reviewer(AgentProperties.defaults()).review(run(8), W, control).status())
                .isEqualTo(AgentRunStatus.COMPLETED);
    }

    // ------------------------------------------------------------------ step budget

    @Test
    void aRoundLargerThanTheRemainingStepsRunsNoToolAndFinalizesWithoutTools() {
        respond(toolCalls(new DefaultUsage(100, 10), call("c1", "readFile", "{\"path\":\"src/A.java\"}"),
                        call("c2", "readFile", "{\"path\":\"src/A.java\",\"startLine\":2}")),
                text(FINAL, new DefaultUsage(100, 10)));
        AgentReviewer.Outcome out = reviewer(AgentProperties.defaults()).review(run(1), W, control);

        assertThat(out.status()).isEqualTo(AgentRunStatus.STEP_LIMIT_REACHED);
        assertThat(out.errorCode()).isEqualTo(AgentErrorCode.STEP_LIMIT);
        assertThat(out.report().findings()).hasSize(1);          // the final review is still validated and kept
        verify(runs, never()).startStep(any(), anyLong(), anyString(), anyInt(), anyString(), anyMap());
        verify(github, never()).getFileAtCommit(anyLong(), anyString(), anyString(), anyString());
        OpenAiChatOptions finalize = (OpenAiChatOptions) prompts.get(1).getOptions();
        assertThat(finalize.getToolCallbacks()).isNullOrEmpty();
        List<Message> msgs = prompts.get(1).getInstructions();
        assertThat(msgs.get(msgs.size() - 1).getText()).isEqualTo(AgentReviewer.FINALIZE_INSTRUCTION);
    }

    @Test
    void aModelThatNeverStopsCallingToolsIsCutOffAtTheStepLimit() {
        respond(toolCalls(new DefaultUsage(100, 10), call("c", "readFile", "{\"path\":\"src/A.java\"}")),
                toolCalls(new DefaultUsage(100, 10), call("c", "readFile", "{\"path\":\"src/A.java\"}")),
                toolCalls(new DefaultUsage(100, 10), call("c", "readFile", "{\"path\":\"src/A.java\"}")),
                text(FINAL, new DefaultUsage(100, 10)));
        AgentReviewer.Outcome out = reviewer(AgentProperties.defaults()).review(run(2), W, control);
        assertThat(out.status()).isEqualTo(AgentRunStatus.STEP_LIMIT_REACHED);
        verify(runs, times(2)).startStep(any(), anyLong(), anyString(), anyInt(), anyString(), anyMap());
        assertThat(prompts).hasSizeLessThanOrEqualTo(2 + 2);     // maxSteps + 2 model calls at most
    }

    @Test
    void unknownToolsAndBadArgumentsAreAnsweredWithoutRunningAnything() {
        respond(toolCalls(new DefaultUsage(100, 10), call("c1", "deleteBranch", "{}")),
                toolCalls(new DefaultUsage(100, 10), call("c2", "readFile", "not json")),
                text(FINAL, new DefaultUsage(100, 10)));
        AgentReviewer.Outcome out = reviewer(AgentProperties.defaults()).review(run(8), W, control);
        assertThat(out.status()).isEqualTo(AgentRunStatus.COMPLETED);
        verify(runs, never()).startStep(any(), anyLong(), anyString(), anyInt(), anyString(), anyMap());
        List<Message> last = prompts.get(2).getInstructions();
        String responses = last.stream().filter(m -> m instanceof ToolResponseMessage)
                .flatMap(m -> ((ToolResponseMessage) m).getResponses().stream()).map(ToolResponseMessage.ToolResponse::responseData)
                .reduce("", String::concat);
        assertThat(responses).contains("UNKNOWN_TOOL", "INVALID_TOOL_ARGUMENTS");
    }

    // ------------------------------------------------------------------ token budget

    @Test
    void noModelCallWhenTheFirstReservationIsUnavailable() {
        // input cap 100 tokens: the system prompt alone does not fit
        AgentProperties tiny = new AgentProperties(null, null, 2000, 100, 1000, null, null, null, null, null, null);
        AgentReviewer.Outcome out = reviewer(tiny).review(run(8), W, control);
        assertThat(out.status()).isEqualTo(AgentRunStatus.BUDGET_EXCEEDED);
        assertThat(out.errorCode()).isEqualTo(AgentErrorCode.TOKEN_BUDGET_EXHAUSTED);
        assertThat(out.totalTokens()).isZero();
        verify(chat, never()).call(any(Prompt.class));
    }

    @Test
    void missingUsageIsChargedAsTheFullReservationAndStopsTheNextCall() {
        // total 4500: the first call fits (estimate + 1000 output), but charged in full without usage it leaves
        // too little for a second reservation, so the loop stops BEFORE a second request
        AgentProperties props = new AgentProperties(null, null, 4500, 3500, 1000, null, null, null, null, null, null);
        respond(toolCalls(null, call("c1", "readFile", "{\"path\":\"src/A.java\"}")), text(FINAL, null));
        AgentReviewer.Outcome out = reviewer(props).review(run(8), W, control);
        assertThat(prompts).hasSize(1);
        assertThat(out.status()).isEqualTo(AgentRunStatus.BUDGET_EXCEEDED);
        assertThat(out.totalTokens()).isGreaterThan(1000);   // output cap charged even though no usage came back
    }

    @Test
    void zeroUsageIsNotTreatedAsFree() {
        respond(text(FINAL, new DefaultUsage(0, 0)));
        AgentReviewer.Outcome out = reviewer(AgentProperties.defaults()).review(run(8), W, control);
        assertThat(out.status()).isEqualTo(AgentRunStatus.COMPLETED);
        assertThat(out.totalTokens()).isGreaterThan(1000);
    }

    @Test
    void conversationHistoryIsBoundedBeforeEveryCall() {
        AgentProperties props = new AgentProperties(null, null, 60_000, 6000, 1000, null, null, null, null, null, 120_000);
        when(github.getFileAtCommit(7L, "o/r", "src/A.java", HEAD)).thenReturn("x".repeat(200) + "\n" + ("y".repeat(100) + "\n").repeat(299));
        ChatResponse more = toolCalls(new DefaultUsage(100, 10), call("c", "readFile", "{\"path\":\"src/A.java\"}"));
        respond(more, more, more, more, text(FINAL, new DefaultUsage(100, 10)));
        AgentReviewer.Outcome out = reviewer(props).review(run(8), W, control);
        assertThat(out.status()).isEqualTo(AgentRunStatus.COMPLETED);
        TokenBudget probe = new TokenBudget(60_000, 6000, 1000);
        for (Prompt p : prompts) {
            long schema = 0;
            if (p.getOptions() instanceof OpenAiChatOptions o && o.getToolCallbacks() != null) {
                for (ToolCallback cb : o.getToolCallbacks()) {
                    schema += AgentReviewer.utf8(cb.getToolDefinition().description())
                            + AgentReviewer.utf8(cb.getToolDefinition().inputSchema()) + AgentReviewer.utf8(cb.getToolDefinition().name());
                }
            }
            int estimate = probe.estimate(AgentReviewer.Conversation.bytes(p.getInstructions()) + schema,
                    p.getInstructions().size());
            assertThat(estimate).isLessThanOrEqualTo(6000);
        }
        String toolData = prompts.get(prompts.size() - 1).getInstructions().stream()
                .filter(m -> m instanceof ToolResponseMessage)
                .flatMap(m -> ((ToolResponseMessage) m).getResponses().stream())
                .map(ToolResponseMessage.ToolResponse::responseData).reduce("", String::concat);
        assertThat(toolData).contains("OMITTED");   // older tool outputs were replaced, not resent in full
    }

    // ------------------------------------------------------------------ failures

    @Test
    void modelFailureIsSafeAndCharged() {
        when(chat.call(any(Prompt.class))).thenThrow(new RuntimeException("HTTP 500 from provider with key sk-secret"));
        AgentReviewer.Outcome out = reviewer(AgentProperties.defaults()).review(run(8), W, control);
        assertThat(out.status()).isEqualTo(AgentRunStatus.FAILED);
        assertThat(out.errorCode()).isEqualTo(AgentErrorCode.MODEL_FAILED);
        assertThat(out.totalTokens()).isGreaterThan(1000);   // a failed request may have been billed
        assertThat(out.toString()).doesNotContain("sk-secret");
    }

    @Test
    void gitHubFailuresMapToTheirCodes() {
        when(github.getPullRequest(7L, "o/r", 3)).thenThrow(new GitHubPrException(AgentErrorCode.NOT_FOUND));
        AgentReviewer.Outcome out = reviewer(AgentProperties.defaults()).review(run(8), W, control);
        assertThat(out.status()).isEqualTo(AgentRunStatus.FAILED);
        assertThat(out.errorCode()).isEqualTo(AgentErrorCode.NOT_FOUND);
        verifyNoInteractions(chat);
    }

    @Test
    void prMovingDuringTheReviewFailsBeforeAnythingIsReturned() {
        when(github.assertSnapshot(7L, "o/r", 3, HEAD, BASE))
                .thenReturn(new GitHubPrClient.PullRequest(3, "open", HEAD, BASE, "main", 1))
                .thenThrow(new GitHubPrException(AgentErrorCode.PR_CHANGED_DURING_REVIEW));
        respond(text(FINAL, new DefaultUsage(100, 10)));
        AgentReviewer.Outcome out = reviewer(AgentProperties.defaults()).review(run(8), W, control);
        assertThat(out.errorCode()).isEqualTo(AgentErrorCode.PR_CHANGED_DURING_REVIEW);
        assertThat(out.report()).isNull();
    }

    @Test
    void incompleteCoverageIsIncompleteNotCompleted() {
        when(github.listChangedFiles(eq(7L), eq("o/r"), any(), anyInt())).thenReturn(new GitHubPrClient.ChangedFiles(
                List.of(new GitHubPrClient.ChangedFile("src/A.java", "modified")), false, true));
        respond(text(FINAL, new DefaultUsage(100, 10)));
        AgentReviewer.Outcome out = reviewer(AgentProperties.defaults()).review(run(8), W, control);
        assertThat(out.status()).isEqualTo(AgentRunStatus.INCOMPLETE);
        assertThat(out.errorCode()).isEqualTo(AgentErrorCode.COVERAGE_INCOMPLETE);
        assertThat(out.report().findings()).hasSize(1);
    }

    @Test
    void lostOwnershipOrShutdownStopsBeforeTheNextModelCall() {
        lost.set(true);
        AgentReviewer.Outcome gone = reviewer(AgentProperties.defaults()).review(run(8), W, control);
        assertThat(gone.ownershipLost()).isTrue();
        verify(chat, never()).call(any(Prompt.class));

        lost.set(false);
        stop.set(true);
        AgentReviewer.Outcome stopped = reviewer(AgentProperties.defaults()).review(run(8), W, control);
        assertThat(stopped.status()).isEqualTo(AgentRunStatus.FAILED);
        assertThat(stopped.errorCode()).isEqualTo(AgentErrorCode.AGENT_SHUTDOWN);
        assertThat(stopped.ownershipLost()).isFalse();
        verify(chat, never()).call(any(Prompt.class));
    }

    @Test
    void exactlyTheThreeReadOnlyToolsAreOffered() {
        assertThat(AgentReviewer.TOOL_NAMES).containsExactlyInAnyOrder("getPrDiff", "readFile", "searchCode");
    }
}
