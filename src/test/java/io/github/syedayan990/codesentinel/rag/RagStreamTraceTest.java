package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.rag.api.RagStreamEvent;
import io.github.syedayan990.codesentinel.rag.trace.RagTrace;
import io.github.syedayan990.codesentinel.rag.trace.RecordingRagTrace;
import io.github.syedayan990.codesentinel.rag.trace.RecordingRagTrace.TraceSnapshot;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Outcome;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.StreamMark;
import io.github.syedayan990.codesentinel.rag.trace.UsageRecord;
import io.github.syedayan990.codesentinel.rag.trace.UsageStatus;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponse;
import reactor.core.publisher.Flux;
import reactor.test.scheduler.VirtualTimeScheduler;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.mockito.Mockito.lenient;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.SHA;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.chunk;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.props;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.repo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * Streaming instrumentation through the real flow: RagService.prepare(trace) then
 * RagStreamService.start(prepared, EvalSink). Virtual time; mocked provider stream; no network.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RagStreamTraceTest {

    private static final long USER = 7L;
    private static final long REPO = 10L;
    private static final String QUESTION = "Q-MARKER-77bb How are refunds processed?";

    @Mock private PermissionFilter permissionFilter;
    @Mock private EmbeddingModel embeddingModel;
    @Mock private HybridRetriever retriever;
    @Mock private ChatClient.Builder chatClientBuilder;
    @Mock private ChatClient chatClient;
    @Mock private ChatClient.ChatClientRequestSpec requestSpec;
    @Mock private ChatClient.StreamResponseSpec streamSpec;

    private VirtualTimeScheduler time;
    private RagService rag;
    private RagStreamService streams;

    @BeforeEach
    void setUp() {
        when(chatClientBuilder.build()).thenReturn(chatClient);
        rag = new RagService(permissionFilter, embeddingModel, retriever,
                new PromptBuilder(props(24000)), new CitationExtractor(),
                new GroundingVerifier(new CitationExtractor()), props(24000), chatClientBuilder);
        time = VirtualTimeScheduler.create();
        streams = new RagStreamService(rag, new CitationExtractor(),
                new RagStreamProperties(Duration.ofSeconds(30), Duration.ofSeconds(120), Duration.ofSeconds(10)),
                time);
        when(permissionFilter.requireIndexedRepo(USER, REPO)).thenReturn(repo(REPO, USER, "octo/shop", SHA));
        when(embeddingModel.embedForResponse(List.of(QUESTION)))
                .thenReturn(new EmbeddingResponse(List.of(new Embedding(new float[1536], 0))));
        when(retriever.retrieve(eq(USER), eq(REPO), eq(QUESTION), any())).thenReturn(new RetrievalResult(List.of(
                new ScoredChunk(chunk(101, "src/Refund.java", "Refund.apply",
                        "void apply() { refundService.process(order); }"), 0.03, 0.2, 1.0)), 1, 1, 0.2, 1));
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        lenient().when(requestSpec.options(any())).thenReturn(requestSpec);   // Per-request options
        when(requestSpec.stream()).thenReturn(streamSpec);
    }

    @AfterEach
    void tearDown() {
        time.dispose();
    }

    /** A text chunk as the real stream delivers it: all-zero placeholder usage. */
    private static ChatResponse text(String t) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(t))),
                ChatResponseMetadata.builder().model("gpt-test-2026-01-01").usage(new DefaultUsage(0, 0, 0)).build());
    }

    private static ChatResponse bare(String t) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(t))));
    }

    private static ChatResponse usageOnly(int prompt, int completion) {
        return new ChatResponse(List.of(), ChatResponseMetadata.builder().model("gpt-test-2026-01-01")
                .usage(new DefaultUsage(prompt, completion, prompt + completion, null, 64L, null)).build());
    }

    private record Run(RecordingRagTrace trace, EvalSink sink, RagStreamService.Handle handle) {
        TraceSnapshot s() {
            return trace.snapshot();
        }
    }

    private Run start(Flux<ChatResponse> provider) {
        when(streamSpec.chatResponse()).thenReturn(provider);
        RecordingRagTrace trace = new RecordingRagTrace();
        EvalSink sink = new EvalSink(trace, List.of("Refund.apply"));
        RagStreamService.Handle h = streams.start(rag.prepare(USER, REPO, QUESTION, trace), sink);
        return new Run(trace, sink, h);
    }

    @Test
    void normalStreamWithUsageOnlyTerminalChunk() {
        Run r = start(Flux.just(text("Refunds are applied by "), text("`Refund.apply` [1]."), usageOnly(800, 30)));
        TraceSnapshot s = r.s();
        assertThat(s.streamMarkMs().keySet()).containsExactlyInAnyOrder(StreamMark.PROVIDER_FIRST_CHUNK,
                StreamMark.PROVIDER_FIRST_TEXT, StreamMark.SINK_FIRST_TOKEN, StreamMark.STREAM_DONE);
        assertThat(s.chatLogicalCalls()).isEqualTo(1);           // three chunks, one invocation
        assertThat(s.chatUsage()).isEqualTo(UsageRecord.chat(800, 30, 64, null));
        assertThat(s.responseModel()).isEqualTo("gpt-test-2026-01-01");
        assertThat(s.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(s.totalMs()).isNotNull();
        assertThat(s.accountingAnomalies()).isZero();
        assertThat(r.sink().terminal().done()).isTrue();
        assertThat(r.sink().terminal().found()).isTrue();
        assertThat(r.sink().terminal().mentionsAll()).isTrue();
        assertThat(r.sink().terminal().citedPaths()).containsExactly("src/Refund.java");
        assertThat(r.sink().terminal().toString()).doesNotContain("Refunds are applied");
    }

    @Test
    void emptyUsagePlaceholdersOnlyStayEmptyUsageNotZero() {
        Run r = start(Flux.just(text("Refunds use `Refund.apply` [1].")));
        assertThat(r.s().chatUsage().status()).isEqualTo(UsageStatus.EMPTY_USAGE);
        assertThat(r.s().chatUsage().inputTokens()).isNull();
        assertThat(r.s().chatLogicalCalls()).isEqualTo(1);

        Run explicit = start(Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("x [1]."))),
                ChatResponseMetadata.builder().usage(new EmptyUsage()).build())));
        assertThat(explicit.s().chatUsage().status()).isEqualTo(UsageStatus.EMPTY_USAGE);
    }

    @Test
    void chunkWithDefaultMetadataIsSpringAisEmptyUsagePlaceholder() {
        // new ChatResponse(generations) attaches default metadata whose usage is EmptyUsage.
        Run r = start(Flux.just(bare("Refunds use `Refund.apply` [1].")));
        assertThat(r.s().chatUsage().status()).isEqualTo(UsageStatus.EMPTY_USAGE);
        assertThat(r.s().outcome()).isEqualTo(Outcome.COMPLETED);
    }

    @Test
    void noUsageObjectAtAllIsMissing() {
        Run r = start(Flux.empty());
        assertThat(r.s().chatLogicalCalls()).isEqualTo(1);
        assertThat(r.s().chatUsage().status()).isEqualTo(UsageStatus.MISSING);
        assertThat(r.s().outcome()).isEqualTo(Outcome.FAILED);
        assertThat(r.s().failureCode()).isEqualTo(RagStreamService.CODE_EMPTY);
        assertThat(r.s().streamMarkMs()).doesNotContainKey(StreamMark.PROVIDER_FIRST_CHUNK);
    }

    @Test
    void idleTimeoutIsTimeoutWithMissingUsage() {
        Run r = start(Flux.concat(Flux.just(text("Refunds ")), Flux.never()));
        time.advanceTimeBy(Duration.ofSeconds(31));
        TraceSnapshot s = r.s();
        assertThat(s.outcome()).isEqualTo(Outcome.TIMEOUT);
        assertThat(s.failureCode()).isEqualTo(RagStreamService.CODE_IDLE);
        assertThat(s.chatLogicalCalls()).isEqualTo(1);
        assertThat(s.chatUsage().status()).isEqualTo(UsageStatus.EMPTY_USAGE); // only placeholders arrived
        assertThat(s.streamMarkMs()).containsKey(StreamMark.STREAM_DONE);
        assertThat(r.sink().terminal().failureCode()).isEqualTo(RagStreamService.CODE_IDLE);
    }

    @Test
    void deadlineIsTimeout() {
        Run r = start(Flux.never());
        time.advanceTimeBy(Duration.ofSeconds(121));
        assertThat(r.s().outcome()).isEqualTo(Outcome.TIMEOUT);
        assertThat(r.s().chatUsage().status()).isEqualTo(UsageStatus.MISSING);
        assertThat(r.s().streamMarkMs()).doesNotContainKey(StreamMark.PROVIDER_FIRST_CHUNK);
    }

    @Test
    void cancelIsCancelledWithMissingUsage() {
        Run r = start(Flux.never());
        r.handle().cancel();
        TraceSnapshot s = r.s();
        assertThat(s.outcome()).isEqualTo(Outcome.CANCELLED);
        assertThat(s.chatLogicalCalls()).isEqualTo(1);
        assertThat(s.chatUsage().status()).isEqualTo(UsageStatus.MISSING);
        assertThat(s.totalMs()).isNotNull();
        assertThat(r.sink().terminal()).isNull();
    }

    @Test
    void providerErrorIsFailedWithSafeCode() {
        Run r = start(Flux.error(new IOException("sk-secret connection reset")));
        TraceSnapshot s = r.s();
        assertThat(s.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(s.failureCode()).isEqualTo(RagStreamService.CODE_LLM);
        assertThat(s.chatLogicalCalls()).isEqualTo(1);
        assertThat(s.chatUsage().status()).isEqualTo(UsageStatus.MISSING);
        assertThat(s.toString()).doesNotContain("sk-secret");
    }

    @Test
    void gateStoppedStreamMakesNoChatCall() {
        when(retriever.retrieve(eq(USER), eq(REPO), eq(QUESTION), any()))
                .thenReturn(new RetrievalResult(List.of(), 0, 0, null, 0));
        Run r = start(Flux.never());
        assertThat(r.s().chatLogicalCalls()).isZero();
        assertThat(r.s().chatUsage().status()).isEqualTo(UsageStatus.NOT_APPLICABLE);
        assertThat(r.s().outcome()).isEqualTo(Outcome.NOT_CALLED);
        assertThat(r.sink().terminal().found()).isFalse();
    }

    @Test
    void tracingDoesNotChangeTheEventsTheClientReceives() {
        Flux<ChatResponse> provider = Flux.just(text("Refunds are applied by "), text("`Refund.apply` [1]."),
                usageOnly(800, 30));
        when(streamSpec.chatResponse()).thenReturn(provider);
        List<RagStreamEvent> noop = collect(RagTrace.NOOP);
        List<RagStreamEvent> traced = collect(new RecordingRagTrace());
        assertThat(normalize(traced)).isEqualTo(normalize(noop));
    }

    private List<RagStreamEvent> collect(RagTrace trace) {
        List<RagStreamEvent> events = new ArrayList<>();
        streams.start(rag.prepare(USER, REPO, QUESTION, trace), new RagStreamService.Sink() {
            @Override
            public void send(RagStreamEvent event) {
                events.add(event);
            }

            @Override
            public void complete() {
            }
        });
        return events;
    }

    /** Drops the per-stream request id and the measured latency. */
    private static List<String> normalize(List<RagStreamEvent> events) {
        return events.stream().map(e -> {
            if (e instanceof RagStreamEvent.Meta) {
                return "meta";
            }
            if (e instanceof RagStreamEvent.Status st) {
                return "status:" + st.stage() + ":" + st.detail();      // Elapsed time is not compared
            }
            if (e instanceof RagStreamEvent.Done d) {
                return new RagStreamEvent.Done(d.found(), d.grounded(), d.citations(), d.usage(), d.model(), 0,
                        d.answer()).toString();
            }
            return e.toString();
        }).toList();
    }
}
