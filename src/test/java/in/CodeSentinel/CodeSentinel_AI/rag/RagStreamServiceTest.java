package in.CodeSentinel.CodeSentinel_AI.rag;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import in.CodeSentinel.CodeSentinel_AI.rag.api.ChatAnswer;
import in.CodeSentinel.CodeSentinel_AI.rag.api.RagStreamEvent;
import in.CodeSentinel.CodeSentinel_AI.rag.api.UsageInfo;
import in.CodeSentinel.CodeSentinel_AI.repos.Repo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.slf4j.LoggerFactory;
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
import reactor.core.publisher.Sinks;
import reactor.test.publisher.PublisherProbe;
import reactor.test.scheduler.VirtualTimeScheduler;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static in.CodeSentinel.CodeSentinel_AI.rag.RagTestFixtures.SHA;
import static in.CodeSentinel.CodeSentinel_AI.rag.RagTestFixtures.chunk;
import static in.CodeSentinel.CodeSentinel_AI.rag.RagTestFixtures.props;
import static in.CodeSentinel.CodeSentinel_AI.rag.RagTestFixtures.repo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * RagStreamService over a real RagService (real PromptBuilder, CitationExtractor,
 * GroundingVerifier) with mocked permission, embedding, retrieval and chat client.
 * Time is virtual; no OpenAI, PostgreSQL or Redis call is made.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RagStreamServiceTest {

    private static final long USER = 7L;
    private static final long REPO = 10L;
    private static final String QUESTION = "Q-MARKER-91c2 How are refunds processed?";
    private static final String FAKE_SECRET = "sk-test-FAKE-NOT-A-REAL-KEY-000000";

    @Mock private PermissionFilter permissionFilter;
    @Mock private EmbeddingModel embeddingModel;
    @Mock private HybridRetriever retriever;
    @Mock private ChatClient.Builder chatClientBuilder;
    @Mock private ChatClient chatClient;
    @Mock private ChatClient.ChatClientRequestSpec requestSpec;
    @Mock private ChatClient.StreamResponseSpec streamSpec;
    @Mock private ChatClient.CallResponseSpec callSpec;

    private VirtualTimeScheduler time;
    private RagService rag;
    private RagStreamService streams;
    private RecordingSink sink;
    private ListAppender<ILoggingEvent> logs;
    private Logger streamLogger;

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
        sink = new RecordingSink();

        Repo repo = repo(REPO, USER, "octo/shop", SHA);
        when(permissionFilter.requireIndexedRepo(USER, REPO)).thenReturn(repo);
        when(embeddingModel.embedForResponse(List.of(QUESTION)))
                .thenReturn(new EmbeddingResponse(List.of(new Embedding(new float[1536], 0))));
        when(retriever.retrieve(org.mockito.ArgumentMatchers.eq(USER), org.mockito.ArgumentMatchers.eq(REPO),
                org.mockito.ArgumentMatchers.eq(QUESTION), org.mockito.ArgumentMatchers.any()))
                .thenReturn(twoChunks());

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        lenient().when(requestSpec.options(any())).thenReturn(requestSpec);   // Phase H: per-request options
        when(requestSpec.stream()).thenReturn(streamSpec);
        when(requestSpec.call()).thenReturn(callSpec);

        streamLogger = (Logger) LoggerFactory.getLogger(RagStreamService.class);
        logs = new ListAppender<>();
        logs.start();
        streamLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        streamLogger.detachAppender(logs);
        time.dispose();
    }

    // ---- helpers ------------------------------------------------------------------

    private static RetrievalResult twoChunks() {
        return new RetrievalResult(List.of(
                new ScoredChunk(chunk(101, "src/Refund.java", "Refund.apply",
                        "void apply() { refundService.process(order); }"), 0.03, 0.2, 1.0),
                new ScoredChunk(chunk(202, "src/Order.java", "Order", "class Order {}"), 0.02, 0.3, null)),
                2, 1, 0.2);
    }

    static ChatResponse text(String t) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(t))));
    }

    static ChatResponse usageOnly(int prompt, int completion) {
        return new ChatResponse(List.of(),
                ChatResponseMetadata.builder().model("gpt-test").usage(new DefaultUsage(prompt, completion)).build());
    }

    private void provider(Flux<ChatResponse> flux) {
        when(streamSpec.chatResponse()).thenReturn(flux);
    }

    private void providerChunks(String... chunks) {
        provider(Flux.fromIterable(Arrays.stream(chunks).map(RagStreamServiceTest::text).toList()));
    }

    private RagStreamService.Handle start() {
        return streams.start(rag.prepare(USER, REPO, QUESTION), sink);
    }

    /** The blocking /api/chat result for the same raw model output. */
    private ChatAnswer syncAnswer(String raw) {
        when(callSpec.chatResponse()).thenReturn(text(raw));
        return rag.ask(USER, REPO, QUESTION);
    }

    static final class RecordingSink implements RagStreamService.Sink {
        final List<RagStreamEvent> events = new ArrayList<>();
        int completions;
        Predicate<RagStreamEvent> failOn = e -> false;

        @Override
        public void send(RagStreamEvent event) throws IOException {
            if (failOn.test(event)) {
                throw new IOException("Broken pipe");
            }
            events.add(event);
        }

        @Override
        public void complete() {
            completions++;
        }

        String tokens() {
            StringBuilder sb = new StringBuilder();
            events.stream().filter(e -> e instanceof RagStreamEvent.Token)
                    .forEach(e -> sb.append(((RagStreamEvent.Token) e).t()));
            return sb.toString();
        }

        long tokenEvents() {
            return events.stream().filter(e -> e instanceof RagStreamEvent.Token).count();
        }

        long heartbeats() {
            return events.stream().filter(e -> e instanceof RagStreamEvent.Heartbeat).count();
        }

        long terminals() {
            return events.stream()
                    .filter(e -> e instanceof RagStreamEvent.Done || e instanceof RagStreamEvent.Failure).count();
        }

        RagStreamEvent.Done done() {
            return events.stream().filter(e -> e instanceof RagStreamEvent.Done)
                    .map(e -> (RagStreamEvent.Done) e).findFirst().orElseThrow();
        }

        RagStreamEvent.Failure failure() {
            return events.stream().filter(e -> e instanceof RagStreamEvent.Failure)
                    .map(e -> (RagStreamEvent.Failure) e).findFirst().orElseThrow();
        }

        RagStreamEvent last() {
            return events.get(events.size() - 1);
        }
    }

    private void assertSingleTerminalLastAndCompletedOnce() {
        assertThat(sink.terminals()).isEqualTo(1);
        assertThat(sink.last()).isInstanceOfAny(RagStreamEvent.Done.class, RagStreamEvent.Failure.class);
        assertThat(sink.completions).isEqualTo(1);
        assertThat(streams.activeStreams()).isZero();
    }

    // ---- success --------------------------------------------------------------------

    @Test
    void successStreamsMetaTokensAndOneDoneWithFinalSanitizedAnswer() {
        provider(Flux.just(
                text("Refunds go through "), text("`Refund.apply` [1"), text("]. Orders are "),
                text("in [2, 9]. Made up [7]."), usageOnly(100, 20)));

        start();

        assertThat(sink.events.get(0)).isInstanceOf(RagStreamEvent.Meta.class);
        RagStreamEvent.Meta meta = (RagStreamEvent.Meta) sink.events.get(0);
        assertThat(meta.requestId()).isNotBlank();
        assertThat(meta.excerptsSent()).isEqualTo(2);
        assertThat(sink.tokenEvents()).isGreaterThan(1);

        RagStreamEvent.Done done = sink.done();
        assertThat(done.found()).isTrue();
        assertThat(done.answer()).isEqualTo("Refunds go through `Refund.apply` [1]. Orders are in [2]. Made up .");
        assertThat(sink.tokens()).isEqualTo(done.answer());
        assertThat(done.citations()).extracting("id").containsExactly(1, 2);
        assertThat(done.citations().get(0).url()).contains("/blob/" + SHA + "/src/Refund.java#L10-L20");
        assertThat(done.usage()).isEqualTo(new UsageInfo(100, 20, 120));
        assertThat(done.model()).isEqualTo("gpt-test");
        assertSingleTerminalLastAndCompletedOnce();
    }

    @Test
    void streamedAndBlockingAnswersAreIdenticalForTheSameModelOutput() {
        List<String> outputs = List.of(
                "Refunds go through `Refund.apply` [1]. Orders are in [2, 9]. Made up [7].",
                "It reads args[1] and buf[7] [2]. Example:\n```java\nint x = items[0];   // [9]\n```\nAlso `arr[5]` is checked [1].",
                "It is in [5] and [3, 4].",
                "  NOT_FOUND_IN_REPO \n",
                "NOT_FOUND_IN_REPO but maybe [1].",
                "Uncited claim that says NOT_FOUND_IN_REPO.",
                "Snippet [1]:\n```\nreturn list[2]; // [3] [9]",
                "Unmatched `code [1] stays prose [2].",
                "");

        for (String raw : outputs) {
            ChatAnswer sync = syncAnswer(raw);

            sink = new RecordingSink();
            List<ChatResponse> chunks = new ArrayList<>();
            for (int i = 0; i < raw.length(); i += 3) {
                chunks.add(text(raw.substring(i, Math.min(raw.length(), i + 3))));
            }
            if (raw.isEmpty()) {
                chunks.add(text(""));
            }
            provider(Flux.fromIterable(chunks));
            start();

            RagStreamEvent.Done done = sink.done();
            assertThat(done.answer()).as(raw).isEqualTo(sync.answer());
            assertThat(done.found()).as(raw).isEqualTo(sync.found());
            assertThat(done.grounded()).as(raw).isEqualTo(sync.grounded());
            assertThat(done.citations()).as(raw).isEqualTo(sync.citations());
            if (sync.found()) {
                assertThat(sink.tokens()).as(raw).isEqualTo(sync.answer());
            } else {
                // Phase I: a not-found reply may have shown text before it was known (retracted by done.answer)
                assertThat(done.answer()).as(raw).isEqualTo(ChatAnswer.NOT_FOUND_MESSAGE);
            }
        }
    }

    @Test
    void shortCircuitedNotFoundSendsMetaAndDoneWithoutCallingTheModel() {
        when(retriever.retrieve(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(),
                anyString(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new RetrievalResult(List.of(), 0, 0, null));

        start();

        assertThat(sink.events).hasSize(2);
        assertThat(sink.events.get(0)).isInstanceOf(RagStreamEvent.Meta.class);
        RagStreamEvent.Done done = sink.done();
        assertThat(done.found()).isFalse();
        assertThat(done.answer()).isEqualTo(ChatAnswer.NOT_FOUND_MESSAGE);
        assertThat(done.usage()).isNull();
        verifyNoInteractions(chatClient);
        assertSingleTerminalLastAndCompletedOnce();
    }

    // ---- gate behaviour through the stream ----------------------------------------------

    // Phase I: text is released before the first citation (only text that could still be NOT_FOUND_IN_REPO and an
    // unfinished marker are held); the earlier "nothing before the first valid citation" tests changed accordingly.

    @Test
    void textIsReleasedBeforeTheFirstCitationButNeverAnUnfinishedMarker() {
        Sinks.Many<ChatResponse> p = Sinks.many().unicast().onBackpressureBuffer();
        provider(p.asFlux());
        start();

        p.tryEmitNext(text("The refund logic is unverified so far "));
        assertThat(sink.tokens()).isEqualTo("The refund logic is unverified so far");
        p.tryEmitNext(text("["));
        p.tryEmitNext(text("1"));
        assertThat(sink.tokens()).doesNotContain("[");                 // "[1" is held until it is complete
        p.tryEmitNext(text("] and more"));
        assertThat(sink.tokens()).isEqualTo("The refund logic is unverified so far [1] and more");
        p.tryEmitComplete();

        assertThat(sink.done().answer()).isEqualTo(sink.tokens());
    }

    @Test
    void invalidCitationsAreNeverShownAndAreRemovedFromTheFinalAnswer() {
        Sinks.Many<ChatResponse> p = Sinks.many().unicast().onBackpressureBuffer();
        provider(p.asFlux());
        start();

        p.tryEmitNext(text("Made up [7]. Also "));
        p.tryEmitNext(text("[3, 4]. More text\n"));
        assertThat(sink.tokens()).doesNotContain("[7]").doesNotContain("[3");
        p.tryEmitComplete();

        assertThat(sink.done().answer()).isEqualTo("Made up . Also . More text");
        assertThat(sink.tokens()).isEqualTo(sink.done().answer());
        assertThat(sink.done().citations()).isEmpty();
    }

    @Test
    void codeIsStreamedAsCodeAndACitationInsideItIsKept() {
        Sinks.Many<ChatResponse> p = Sinks.many().unicast().onBackpressureBuffer();
        provider(p.asFlux());
        start();

        p.tryEmitNext(text("Use `x[1]` and\n```java\nint a = b; // [1]\n"));
        assertThat(sink.tokens()).startsWith("Use `x[1]` and");
        p.tryEmitNext(text("```\nDone [2]."));
        assertThat(sink.tokens()).startsWith("Use `x[1]` and\n```java");
        p.tryEmitComplete();

        assertThat(sink.tokens()).isEqualTo(sink.done().answer());
        assertThat(sink.done().citations()).extracting("id").containsExactly(2);
    }

    @Test
    void notFoundSentinelSplitAcrossChunksIsNeverReleased() {
        providerChunks("NOT_", "FOUND", "_IN_", "REPO");

        start();

        assertThat(sink.tokenEvents()).isZero();
        assertThat(sink.done().found()).isFalse();
        assertThat(sink.done().answer()).isEqualTo(ChatAnswer.NOT_FOUND_MESSAGE);
        assertThat(sink.done().citations()).isEmpty();
    }

    // ---- metadata ---------------------------------------------------------------------

    @Test
    void missingOrEmptyUsageIsReportedAsNullNotZero() {
        ChatResponse emptyUsage = new ChatResponse(List.of(new Generation(new AssistantMessage(" ok [1]"))),
                ChatResponseMetadata.builder().usage(new EmptyUsage()).build());
        ChatResponse nullText = new ChatResponse(List.of(new Generation(new AssistantMessage((String) null))));
        provider(Flux.just(text("Answer"), nullText, emptyUsage));

        start();

        assertThat(sink.done().usage()).isNull();
        assertThat(sink.done().model()).isNull();
        assertThat(sink.done().answer()).isEqualTo("Answer ok [1]");
    }

    @Test
    void outputWithNoTextAtAllIsAnEmptyResponseError() {
        provider(Flux.just(usageOnly(10, 0)));

        start();

        assertThat(sink.failure().code()).isEqualTo("LLM_EMPTY_RESPONSE");
        assertSingleTerminalLastAndCompletedOnce();
    }

    @Test
    void oversizedOutputIsStoppedAndTheProviderCancelled() {
        PublisherProbe<ChatResponse> probe = PublisherProbe.of(
                Flux.concat(Flux.just(text("x [1] " + "a".repeat(RagStreamService.MAX_RAW_CHARS))), Flux.never()));
        provider(probe.flux());

        start();

        assertThat(sink.failure().code()).isEqualTo("ANSWER_TOO_LONG");
        probe.assertWasCancelled();
        assertSingleTerminalLastAndCompletedOnce();
    }

    // ---- provider errors ---------------------------------------------------------------

    @Test
    void providerErrorBeforeFirstTokenIsSafeErrorEvent() {
        provider(Flux.error(new RuntimeException("401 Incorrect API key provided: " + FAKE_SECRET)));

        start();

        assertThat(sink.tokenEvents()).isZero();
        RagStreamEvent.Failure f = sink.failure();
        assertThat(f.code()).isEqualTo("LLM_UNAVAILABLE");
        assertThat(f.message()).doesNotContain(FAKE_SECRET).doesNotContain("sk-").doesNotContain("Exception");
        assertSingleTerminalLastAndCompletedOnce();
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(m -> m.contains(FAKE_SECRET) || m.contains(QUESTION));
    }

    @Test
    void aRejectedApiKeyIsAClearConfigurationErrorNotARetryHint() {
        com.openai.errors.UnauthorizedException unauthorized =
                org.mockito.Mockito.mock(com.openai.errors.UnauthorizedException.class);
        provider(Flux.error(new RuntimeException("wrapped " + FAKE_SECRET, unauthorized)));

        start();

        assertThat(sink.tokenEvents()).isZero();
        RagStreamEvent.Failure f = sink.failure();
        assertThat(f.code()).isEqualTo("AI_NOT_CONFIGURED");
        assertThat(f.message()).contains("OPENAI_API_KEY").doesNotContain(FAKE_SECRET).doesNotContain("Exception");
        assertSingleTerminalLastAndCompletedOnce();
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .noneMatch(m -> m.contains(FAKE_SECRET) || m.contains(QUESTION));
    }

    @Test
    void providerErrorAfterTokensEndsWithErrorAndNoDone() {
        provider(Flux.concat(Flux.just(text("Refunds use `Refund.apply` [1] and ")),
                Flux.error(new IllegalStateException("connection reset " + FAKE_SECRET))));

        start();

        assertThat(sink.tokens()).isNotEmpty();
        assertThat(sink.events).noneMatch(e -> e instanceof RagStreamEvent.Done);
        assertThat(sink.failure().code()).isEqualTo("LLM_UNAVAILABLE");
        assertThat(sink.events.toString()).doesNotContain(FAKE_SECRET);
        assertSingleTerminalLastAndCompletedOnce();
    }

    @Test
    void providerThatThrowsWhenBuildingTheRequestIsAnErrorEvent() {
        when(requestSpec.stream()).thenThrow(new IllegalStateException("bad config " + FAKE_SECRET));

        start();

        assertThat(sink.failure().code()).isEqualTo("LLM_UNAVAILABLE");
        assertSingleTerminalLastAndCompletedOnce();
    }

    // ---- timeouts and heartbeats ------------------------------------------------------------

    @Test
    void heartbeatsAreSentEveryIntervalWhileWaiting() {
        provider(Flux.never());
        start();

        time.advanceTimeBy(Duration.ofSeconds(25));

        assertThat(sink.heartbeats()).isEqualTo(2);
        assertThat(sink.terminals()).isZero();
    }

    @Test
    void idleTimeoutFiresWithoutProviderProgressAndHeartbeatsDoNotResetIt() {
        PublisherProbe<ChatResponse> probe = PublisherProbe.of(Flux.never());
        provider(probe.flux());
        start();

        time.advanceTimeBy(Duration.ofSeconds(29));
        assertThat(sink.terminals()).isZero();
        assertThat(sink.heartbeats()).isEqualTo(2);

        time.advanceTimeBy(Duration.ofSeconds(1));

        assertThat(sink.failure().code()).isEqualTo("STREAM_IDLE_TIMEOUT");
        probe.assertWasCancelled();
        assertSingleTerminalLastAndCompletedOnce();

        time.advanceTimeBy(Duration.ofSeconds(60));
        assertThat(sink.heartbeats()).isEqualTo(2);    // timers released
        assertThat(sink.terminals()).isEqualTo(1);
    }

    @Test
    void providerProgressResetsTheIdleTimer() {
        Sinks.Many<ChatResponse> p = Sinks.many().unicast().onBackpressureBuffer();
        provider(p.asFlux());
        start();

        time.advanceTimeBy(Duration.ofSeconds(20));
        p.tryEmitNext(text("Part one [1]"));
        time.advanceTimeBy(Duration.ofSeconds(25));     // 45s total, 25s since progress
        assertThat(sink.terminals()).isZero();

        time.advanceTimeBy(Duration.ofSeconds(5));      // 30s since progress
        assertThat(sink.failure().code()).isEqualTo("STREAM_IDLE_TIMEOUT");
        assertThat(sink.events).noneMatch(e -> e instanceof RagStreamEvent.Done);
    }

    @Test
    void maximumDurationEndsAStreamThatKeepsProgressing() {
        Sinks.Many<ChatResponse> p = Sinks.many().unicast().onBackpressureBuffer();
        PublisherProbe<ChatResponse> probe = PublisherProbe.of(p.asFlux());
        provider(probe.flux());
        start();

        for (int i = 0; i < 6; i++) {
            time.advanceTimeBy(Duration.ofSeconds(20));
            if (sink.terminals() == 0) {
                p.tryEmitNext(text("more [1] "));
            }
        }

        assertThat(sink.failure().code()).isEqualTo("STREAM_TIMEOUT");
        probe.assertWasCancelled();
        assertSingleTerminalLastAndCompletedOnce();
    }

    // ---- cancellation and disconnects -------------------------------------------------------

    @Test
    void clientCancelBeforeFirstTokenCancelsTheProviderAndSendsNothingMore() {
        PublisherProbe<ChatResponse> probe = PublisherProbe.of(Flux.never());
        provider(probe.flux());
        RagStreamService.Handle h = start();

        h.cancel();

        probe.assertWasCancelled();
        assertThat(sink.terminals()).isZero();
        assertThat(streams.activeStreams()).isZero();
        time.advanceTimeBy(Duration.ofSeconds(200));
        // only meta and the Phase I thinking step (no thinking heartbeat after the cancel)
        assertThat(sink.events).hasSize(2);
        assertThat(sink.events.get(1)).isInstanceOf(RagStreamEvent.Status.class);
    }

    @Test
    void clientCancelDuringGenerationCancelsTheProvider() {
        Sinks.Many<ChatResponse> p = Sinks.many().unicast().onBackpressureBuffer();
        PublisherProbe<ChatResponse> probe = PublisherProbe.of(p.asFlux());
        provider(probe.flux());
        RagStreamService.Handle h = start();
        p.tryEmitNext(text("Refunds [1] go "));

        h.cancel();
        p.tryEmitNext(text("further [2]"));
        p.tryEmitComplete();

        probe.assertWasCancelled();
        assertThat(sink.tokens()).isEqualTo("Refunds [1] go");
        assertThat(sink.terminals()).isZero();
    }

    @Test
    void brokenConnectionOnTokenWriteStopsTheStream() {
        Sinks.Many<ChatResponse> p = Sinks.many().unicast().onBackpressureBuffer();
        PublisherProbe<ChatResponse> probe = PublisherProbe.of(p.asFlux());
        provider(probe.flux());
        sink.failOn = e -> e instanceof RagStreamEvent.Token;
        start();

        p.tryEmitNext(text("Refunds [1] go "));

        probe.assertWasCancelled();
        assertThat(sink.terminals()).isZero();
        assertThat(sink.completions).isEqualTo(1);
        assertThat(streams.activeStreams()).isZero();
    }

    @Test
    void brokenConnectionOnHeartbeatStopsTheStream() {
        PublisherProbe<ChatResponse> probe = PublisherProbe.of(Flux.never());
        provider(probe.flux());
        sink.failOn = e -> e instanceof RagStreamEvent.Heartbeat;
        start();

        time.advanceTimeBy(Duration.ofSeconds(10));

        probe.assertWasCancelled();
        assertThat(streams.activeStreams()).isZero();
        time.advanceTimeBy(Duration.ofSeconds(60));
        assertThat(sink.terminals()).isZero();
    }

    @Test
    void brokenConnectionOnFinalDoneIsHandledOnce() {
        providerChunks("Answer [1].");
        sink.failOn = e -> e instanceof RagStreamEvent.Done;

        RagStreamService.Handle h = start();
        h.cancel();
        h.transportTimeout();

        assertThat(sink.completions).isEqualTo(1);
        assertThat(sink.terminals()).isZero();
        assertThat(streams.activeStreams()).isZero();
    }

    @Test
    void lateTransportSignalsAfterDoneDoNotProduceASecondTerminalEvent() {
        providerChunks("Answer [1].");
        RagStreamService.Handle h = start();

        h.transportTimeout();
        h.cancel();
        streams.start();
        streams.stop();
        time.advanceTimeBy(Duration.ofSeconds(300));

        assertSingleTerminalLastAndCompletedOnce();
        assertThat(sink.last()).isInstanceOf(RagStreamEvent.Done.class);
    }

    @Test
    void transportTimeoutEndsAnOpenStreamWithTimeoutError() {
        PublisherProbe<ChatResponse> probe = PublisherProbe.of(Flux.never());
        provider(probe.flux());
        RagStreamService.Handle h = start();

        h.transportTimeout();

        assertThat(sink.failure().code()).isEqualTo("STREAM_TIMEOUT");
        probe.assertWasCancelled();
        assertSingleTerminalLastAndCompletedOnce();
    }

    @Test
    void shutdownEndsOpenStreamsAndRejectsNewOnes() {
        PublisherProbe<ChatResponse> probe = PublisherProbe.of(Flux.never());
        provider(probe.flux());
        streams.start();
        start();

        streams.stop();

        assertThat(sink.failure().code()).isEqualTo("SERVER_SHUTTING_DOWN");
        probe.assertWasCancelled();
        assertSingleTerminalLastAndCompletedOnce();

        RecordingSink late = new RecordingSink();
        streams.start(rag.prepare(USER, REPO, QUESTION), late);
        assertThat(late.events).hasSize(1);
        assertThat(((RagStreamEvent.Failure) late.events.get(0)).code()).isEqualTo("SERVER_SHUTTING_DOWN");
        assertThat(late.completions).isEqualTo(1);
    }

    @Test
    void transportTimeoutIsSlightlyLongerThanTheRemainingStreamBudget() {
        RagService.Prepared prepared = rag.prepare(USER, REPO, QUESTION);
        long ms = streams.transportTimeoutMillis(prepared);
        assertThat(ms).isBetween(120_000L, 125_000L);
        assertThat(streams.remaining(prepared)).isLessThanOrEqualTo(Duration.ofSeconds(120));
    }

    // ---- through the real Spring AI ChatClient (only the ChatModel is mocked) ----------------

    private RagStreamService overRealChatClient(org.springframework.ai.chat.model.ChatModel model) {
        when(model.getDefaultOptions()).thenReturn(org.springframework.ai.chat.prompt.ChatOptions.builder().build());
        when(model.getOptions()).thenReturn(org.springframework.ai.chat.prompt.ChatOptions.builder().build());
        RagService real = new RagService(permissionFilter, embeddingModel, retriever,
                new PromptBuilder(props(24000)), new CitationExtractor(),
                new GroundingVerifier(new CitationExtractor()), props(24000), ChatClient.builder(model));
        rag = real;
        return new RagStreamService(real, new CitationExtractor(),
                new RagStreamProperties(Duration.ofSeconds(30), Duration.ofSeconds(120), Duration.ofSeconds(10)),
                time);
    }

    @Test
    void realChatClientPropagatesCancellationToTheModelStream() {
        org.springframework.ai.chat.model.ChatModel model =
                org.mockito.Mockito.mock(org.springframework.ai.chat.model.ChatModel.class);
        Sinks.Many<ChatResponse> upstream = Sinks.many().unicast().onBackpressureBuffer();
        PublisherProbe<ChatResponse> probe = PublisherProbe.of(upstream.asFlux());
        when(model.stream(org.mockito.ArgumentMatchers.any(org.springframework.ai.chat.prompt.Prompt.class)))
                .thenReturn(probe.flux());
        RagStreamService viaClient = overRealChatClient(model);

        RagStreamService.Handle h = viaClient.start(rag.prepare(USER, REPO, QUESTION), sink);
        upstream.tryEmitNext(text("Refunds [1] go "));
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5))
                .until(() -> sink.tokenEvents() > 0);

        h.cancel();

        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).until(probe::wasCancelled);
        assertThat(sink.terminals()).isZero();
    }

    @Test
    void realChatClientDeliversUsageOnlyFinalChunk() {
        org.springframework.ai.chat.model.ChatModel model =
                org.mockito.Mockito.mock(org.springframework.ai.chat.model.ChatModel.class);
        when(model.stream(org.mockito.ArgumentMatchers.any(org.springframework.ai.chat.prompt.Prompt.class)))
                .thenReturn(Flux.just(text("Refunds use "), text("`Refund.apply` [1]."), usageOnly(50, 7)));
        RagStreamService viaClient = overRealChatClient(model);

        viaClient.start(rag.prepare(USER, REPO, QUESTION), sink);
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> sink.terminals() == 1);

        assertThat(sink.done().answer()).isEqualTo("Refunds use `Refund.apply` [1].");
        assertThat(sink.tokens()).isEqualTo(sink.done().answer());
        assertThat(sink.done().usage()).isEqualTo(new UsageInfo(50, 7, 57));
        assertThat(sink.done().model()).isEqualTo("gpt-test");
    }

    @Test
    void textOfIsNullSafe() {
        assertThat(RagStreamService.textOf(null)).isNull();
        assertThat(RagStreamService.textOf(new ChatResponse(List.of()))).isNull();
        assertThat(RagStreamService.textOf(text("a"))).isEqualTo("a");
    }
}
