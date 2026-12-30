package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.rag.api.ChatAnswer;
import io.github.syedayan990.codesentinel.rag.trace.RagTrace;
import io.github.syedayan990.codesentinel.rag.trace.RecordingRagTrace;
import io.github.syedayan990.codesentinel.rag.trace.RecordingRagTrace.TraceSnapshot;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.CallKind;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Outcome;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Stage;
import io.github.syedayan990.codesentinel.rag.trace.UsageRecord;
import io.github.syedayan990.codesentinel.rag.trace.UsageStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;
import org.springframework.http.HttpStatus;

import java.io.InterruptedIOException;
import java.util.List;

import static org.mockito.Mockito.lenient;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.SHA;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.chunk;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.props;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.repo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The real RagService with a recording trace versus NOOP. Permission, embedding, retrieval and
 * the chat client are mocked; no OpenAI, PostgreSQL or Redis call is made.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RagServiceTraceTest {

    private static final long USER = 7L;
    private static final long REPO = 10L;
    private static final String QUESTION = "Q-MARKER-55aa How are refunds processed?";
    private static final String ANSWER = "Refunds are applied by `Refund.apply` [1].";

    @Mock private PermissionFilter permissionFilter;
    @Mock private EmbeddingModel embeddingModel;
    @Mock private HybridRetriever retriever;
    @Mock private ChatClient.Builder chatClientBuilder;
    @Mock private ChatClient chatClient;
    @Mock private ChatClient.ChatClientRequestSpec requestSpec;
    @Mock private ChatClient.CallResponseSpec callSpec;

    private RagService service;
    private final float[] vector = new float[1536];

    @BeforeEach
    void setUp() {
        when(chatClientBuilder.build()).thenReturn(chatClient);
        service = new RagService(permissionFilter, embeddingModel, retriever,
                new PromptBuilder(props(24000)), new CitationExtractor(),
                new GroundingVerifier(new CitationExtractor()), props(24000), chatClientBuilder);
        when(permissionFilter.requireIndexedRepo(USER, REPO)).thenReturn(repo(REPO, USER, "octo/shop", SHA));
        when(embeddingModel.embedForResponse(List.of(QUESTION))).thenReturn(new EmbeddingResponse(
                List.of(new Embedding(vector, 0)),
                new EmbeddingResponseMetadata("text-embedding-test", new DefaultUsage(12, 0, 12))));
        when(retriever.retrieve(USER, REPO, QUESTION, vector)).thenReturn(twoChunks());
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        lenient().when(requestSpec.options(any())).thenReturn(requestSpec);   // Per-request options
        when(requestSpec.call()).thenReturn(callSpec);
        when(callSpec.chatResponse()).thenReturn(response(ANSWER));
    }

    private static RetrievalResult twoChunks() {
        return new RetrievalResult(List.of(
                new ScoredChunk(chunk(101, "src/Refund.java", "Refund.apply", "void apply() { refund(order); }"),
                        0.03, 0.2, 1.0),
                new ScoredChunk(chunk(202, "src/Order.java", "Order", "class Order {}"), 0.02, 0.3, null)),
                2, 1, 0.2, 1);
    }

    private static ChatResponse response(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))),
                ChatResponseMetadata.builder().model("gpt-test-2026-01-01")
                        .usage(new DefaultUsage(900, 40, 940, null, 128L, null)).build());
    }

    private static ChatAnswer withoutLatency(ChatAnswer a) {
        return new ChatAnswer(a.answer(), a.found(), a.grounded(), a.citations(), a.llmCalled(), a.model(),
                a.usage(), a.retrieval(), 0);
    }

    @Test
    void recordingTraceDoesNotChangeTheAnswer() {
        ChatAnswer plain = service.ask(USER, REPO, QUESTION);
        ChatAnswer viaNoop = service.ask(USER, REPO, QUESTION, RagTrace.NOOP);
        ChatAnswer traced = service.ask(USER, REPO, QUESTION, new RecordingRagTrace());
        assertThat(withoutLatency(viaNoop)).isEqualTo(withoutLatency(plain));
        assertThat(withoutLatency(traced)).isEqualTo(withoutLatency(plain));
        assertThat(plain.found()).isTrue();
    }

    @Test
    void blockingTraceCapturesStagesCallsUsageAndExcerptsWithoutText() {
        RecordingRagTrace trace = new RecordingRagTrace();
        service.ask(USER, REPO, QUESTION, trace);
        TraceSnapshot s = trace.snapshot();

        assertThat(s.stageMs().keySet()).containsExactlyInAnyOrder(Stage.PERMISSION, Stage.EMBEDDING,
                Stage.RETRIEVAL, Stage.GATE, Stage.PROMPT_BUILD, Stage.MODEL);
        assertThat(s.totalMs()).isNotNull();
        assertThat(s.embeddingLogicalCalls()).isEqualTo(1);
        assertThat(s.chatLogicalCalls()).isEqualTo(1);
        assertThat(s.embeddingUsage()).isEqualTo(UsageRecord.embedding(12));
        assertThat(s.chatUsage()).isEqualTo(UsageRecord.chat(900, 40, 128, null));
        assertThat(s.responseModel()).isEqualTo("gpt-test-2026-01-01");
        assertThat(s.embeddingModel()).isEqualTo("text-embedding-test");
        assertThat(s.rankedCandidates()).extracting(c -> c.path()).containsExactly("src/Refund.java", "src/Order.java");
        assertThat(s.rankedCandidates().get(0).score()).isEqualTo(0.03);
        assertThat(s.sentExcerpts()).extracting(c -> c.path()).containsExactly("src/Refund.java", "src/Order.java");
        assertThat(s.gateReason()).isNotNull();
        assertThat(s.grounding()).isNotNull();
        assertThat(s.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(s.accountingAnomalies()).isZero();
        // Bounds come from the exact prompt: at least the question's bytes plus framing.
        assertThat(s.chatInputTokenBound()).isGreaterThan((long) QUESTION.length());
        assertThat(s.embeddingInputTokenBound()).isGreaterThanOrEqualTo((long) QUESTION.length());

        String all = s.toString();
        assertThat(all).doesNotContain("Q-MARKER-55aa", "refund(order)", ANSWER);
    }

    @Test
    void gateStoppedRequestHasZeroChatCalls() {
        when(retriever.retrieve(USER, REPO, QUESTION, vector))
                .thenReturn(new RetrievalResult(List.of(), 0, 0, null, 0));
        RecordingRagTrace trace = new RecordingRagTrace();
        ChatAnswer a = service.ask(USER, REPO, QUESTION, trace);

        assertThat(a.llmCalled()).isFalse();
        TraceSnapshot s = trace.snapshot();
        assertThat(s.chatLogicalCalls()).isZero();
        assertThat(s.chatUsage().status()).isEqualTo(UsageStatus.NOT_APPLICABLE);
        assertThat(s.embeddingLogicalCalls()).isEqualTo(1);
        assertThat(s.outcome()).isEqualTo(Outcome.NOT_CALLED);
        assertThat(s.gateReason()).isEqualTo("NO_CHUNKS");
        assertThat(s.stageMs()).doesNotContainKeys(Stage.PROMPT_BUILD, Stage.MODEL);
        verify(chatClient, never()).prompt();
    }

    @Test
    void failureAfterTheChatCallStartedIsOneCallWithMissingUsage() {
        when(callSpec.chatResponse()).thenThrow(new RuntimeException("sk-secret boom"));
        RecordingRagTrace trace = new RecordingRagTrace();
        assertThatThrownBy(() -> service.ask(USER, REPO, QUESTION, trace))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("LLM_UNAVAILABLE");
        TraceSnapshot s = trace.snapshot();
        assertThat(s.chatLogicalCalls()).isEqualTo(1);
        assertThat(s.chatUsage().status()).isEqualTo(UsageStatus.MISSING);
        assertThat(s.failureCode()).isEqualTo("LLM_UNAVAILABLE");
        assertThat(s.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(s.toString()).doesNotContain("sk-secret");
    }

    @Test
    void providerTimeoutIsRecordedAsTimeout() {
        when(callSpec.chatResponse()).thenThrow(new RuntimeException(new InterruptedIOException("timeout")));
        RecordingRagTrace trace = new RecordingRagTrace();
        assertThatThrownBy(() -> service.ask(USER, REPO, QUESTION, trace)).isInstanceOf(ApiException.class);
        assertThat(trace.snapshot().outcome()).isEqualTo(Outcome.TIMEOUT);
    }

    @Test
    void embeddingFailureAndPermissionFailureAreSafeCodes() {
        when(embeddingModel.embedForResponse(anyList())).thenThrow(new RuntimeException("x"));
        RecordingRagTrace t1 = new RecordingRagTrace();
        assertThatThrownBy(() -> service.ask(USER, REPO, QUESTION, t1)).isInstanceOf(ApiException.class);
        assertThat(t1.snapshot().embeddingLogicalCalls()).isEqualTo(1);
        assertThat(t1.snapshot().embeddingUsage().status()).isEqualTo(UsageStatus.MISSING);
        assertThat(t1.snapshot().chatLogicalCalls()).isZero();
        assertThat(t1.snapshot().failureCode()).isEqualTo("LLM_UNAVAILABLE");

        when(permissionFilter.requireIndexedRepo(USER, REPO))
                .thenThrow(new ApiException(HttpStatus.NOT_FOUND, "REPO_NOT_FOUND", "Repository not found."));
        RecordingRagTrace t2 = new RecordingRagTrace();
        assertThatThrownBy(() -> service.ask(USER, REPO, QUESTION, t2)).isInstanceOf(ApiException.class);
        assertThat(t2.snapshot().failureCode()).isEqualTo("REPO_NOT_FOUND");
        assertThat(t2.snapshot().embeddingLogicalCalls()).isZero();
    }

    @Test
    void budgetVetoStopsTheCallBeforeAnythingIsSent() {
        RecordingRagTrace chatVeto = new RecordingRagTrace((kind, bound) -> {
            if (kind == CallKind.CHAT) {
                throw new IllegalStateException("BUDGET");
            }
        });
        assertThatThrownBy(() -> service.ask(USER, REPO, QUESTION, chatVeto))
                .isInstanceOf(IllegalStateException.class).hasMessage("BUDGET");
        verify(chatClient, never()).prompt();
        assertThat(chatVeto.snapshot().chatLogicalCalls()).isZero();

        org.mockito.Mockito.clearInvocations(embeddingModel, retriever);
        RecordingRagTrace embeddingVeto = new RecordingRagTrace((kind, bound) -> {
            throw new IllegalStateException("BUDGET");
        });
        assertThatThrownBy(() -> service.ask(USER, REPO, QUESTION, embeddingVeto))
                .isInstanceOf(IllegalStateException.class);
        verify(embeddingModel, never()).embedForResponse(List.of(QUESTION));
        verify(retriever, never()).retrieve(any(), any(), any(), any());
    }
}
