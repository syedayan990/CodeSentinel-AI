package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.rag.api.RagStreamEvent;
import in.CodeSentinel.CodeSentinel_AI.repos.Repo;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static org.mockito.Mockito.lenient;
import static in.CodeSentinel.CodeSentinel_AI.rag.RagTestFixtures.SHA;
import static in.CodeSentinel.CodeSentinel_AI.rag.RagTestFixtures.chunk;
import static in.CodeSentinel.CodeSentinel_AI.rag.RagTestFixtures.props;
import static in.CodeSentinel.CodeSentinel_AI.rag.RagTestFixtures.repo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * The bounded SSE writer of RagStreamService with real writer threads and sinks that
 * block like a stalled client. Time-based signals use virtual time; no network,
 * database or OpenAI call is made.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RagStreamWriterTest {

    private static final long USER = 7L;
    private static final long REPO = 10L;
    private static final String QUESTION = "How are refunds processed?";
    private static final Duration WAIT = Duration.ofSeconds(5);

    @Mock private PermissionFilter permissionFilter;
    @Mock private EmbeddingModel embeddingModel;
    @Mock private HybridRetriever retriever;
    @Mock private ChatClient.Builder chatClientBuilder;
    @Mock private ChatClient chatClient;
    @Mock private ChatClient.ChatClientRequestSpec requestSpec;
    @Mock private ChatClient.StreamResponseSpec streamSpec;

    private RagService rag;
    private VirtualTimeScheduler time;
    private final List<ThreadPoolExecutor> pools = new ArrayList<>();
    private final List<CountDownLatch> gates = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(chatClientBuilder.build()).thenReturn(chatClient);
        rag = new RagService(permissionFilter, embeddingModel, retriever,
                new PromptBuilder(props(24000)), new CitationExtractor(),
                new GroundingVerifier(new CitationExtractor()), props(24000), chatClientBuilder);
        time = VirtualTimeScheduler.create();

        Repo repo = repo(REPO, USER, "octo/shop", SHA);
        when(permissionFilter.requireIndexedRepo(USER, REPO)).thenReturn(repo);
        when(embeddingModel.embedForResponse(anyList()))
                .thenReturn(new EmbeddingResponse(List.of(new Embedding(new float[1536], 0))));
        when(retriever.retrieve(any(), any(), anyString(), any())).thenReturn(new RetrievalResult(List.of(
                new ScoredChunk(chunk(101, "src/Refund.java", "Refund.apply", "void apply() {}"), 0.03, 0.2, 1.0)),
                1, 1, 0.2));
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        lenient().when(requestSpec.options(any())).thenReturn(requestSpec);   // Phase H: per-request options
        when(requestSpec.stream()).thenReturn(streamSpec);
    }

    @AfterEach
    void tearDown() {
        gates.forEach(CountDownLatch::countDown);       // never leave a writer thread parked
        pools.forEach(ThreadPoolExecutor::shutdownNow);
        time.dispose();
    }

    // ---- helpers --------------------------------------------------------------------

    private ThreadPoolExecutor pool(int threads, int queue) {
        ThreadPoolExecutor p = new ThreadPoolExecutor(threads, threads, 1, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queue), new ThreadPoolExecutor.AbortPolicy());
        pools.add(p);
        return p;
    }

    private RagStreamService service(Executor writer, int bufferEvents) {
        RagStreamProperties p = new RagStreamProperties(Duration.ofSeconds(30), Duration.ofSeconds(120),
                Duration.ofSeconds(10), 1, 1, bufferEvents);
        return new RagStreamService(rag, new CitationExtractor(), p, time, writer);
    }

    private CountDownLatch gate() {
        CountDownLatch l = new CountDownLatch(1);
        gates.add(l);
        return l;
    }

    private static ChatResponse text(String t) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(t))));
    }

    /** Records events; blocks (like a stalled client) on matching events until released. */
    static final class BlockingSink implements RagStreamService.Sink {
        final List<RagStreamEvent> events = new CopyOnWriteArrayList<>();
        final List<String> threads = new CopyOnWriteArrayList<>();
        final AtomicInteger completions = new AtomicInteger();
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger maxInFlight = new AtomicInteger();
        final CountDownLatch release;
        final Predicate<RagStreamEvent> blockOn;

        BlockingSink(CountDownLatch release, Predicate<RagStreamEvent> blockOn) {
            this.release = release;
            this.blockOn = blockOn;
        }

        static BlockingSink free() {
            return new BlockingSink(new CountDownLatch(0), e -> false);
        }

        @Override
        public void send(RagStreamEvent event) throws IOException {
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                threads.add(Thread.currentThread().getName());
                if (blockOn.test(event)) {
                    try {
                        release.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted write");
                    }
                }
                events.add(event);
            } finally {
                inFlight.decrementAndGet();
            }
        }

        @Override
        public void complete() {
            completions.incrementAndGet();
        }

        boolean ended() {
            return completions.get() > 0;
        }

        long terminals() {
            return events.stream()
                    .filter(e -> e instanceof RagStreamEvent.Done || e instanceof RagStreamEvent.Failure).count();
        }

        String tokens() {
            StringBuilder sb = new StringBuilder();
            events.stream().filter(e -> e instanceof RagStreamEvent.Token)
                    .forEach(e -> sb.append(((RagStreamEvent.Token) e).t()));
            return sb.toString();
        }
    }

    // ---- tests ----------------------------------------------------------------------

    @Test
    void providerThreadIsNeverBlockedByASlowClient() {
        CountDownLatch release = gate();
        BlockingSink sink = new BlockingSink(release, e -> e instanceof RagStreamEvent.Meta);
        Sinks.Many<ChatResponse> provider = Sinks.many().unicast().onBackpressureBuffer();
        when(streamSpec.chatResponse()).thenReturn(provider.asFlux());
        RagStreamService streams = service(pool(2, 16), 512);

        // Every provider callback (and the final finalization) runs on this thread while
        // the client is stalled on its very first write.
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            streams.start(rag.prepare(USER, REPO, QUESTION), sink);
            for (String part : List.of("Refunds go ", "through `Refund.apply` [1", "] and ", "nothing else [1].")) {
                provider.tryEmitNext(text(part));
            }
            provider.tryEmitComplete();
        });
        assertThat(sink.events).isEmpty();
        assertThat(sink.threads).allMatch(t -> !t.equals(Thread.currentThread().getName()));

        release.countDown();
        await().atMost(WAIT).until(sink::ended);

        assertThat(sink.events.get(0)).isInstanceOf(RagStreamEvent.Meta.class);
        assertThat(sink.events.get(sink.events.size() - 1)).isInstanceOf(RagStreamEvent.Done.class);
        RagStreamEvent.Done done = (RagStreamEvent.Done) sink.events.get(sink.events.size() - 1);
        assertThat(sink.tokens()).isEqualTo(done.answer()).isEqualTo("Refunds go through `Refund.apply` [1] and nothing else [1].");
        assertThat(sink.terminals()).isEqualTo(1);
        assertThat(sink.completions.get()).isEqualTo(1);
        assertThat(streams.activeStreams()).isZero();
    }

    @Test
    void eventsKeepTheirOrderPerStreamAcrossManyConcurrentStreams() {
        List<String> parts = new ArrayList<>();
        parts.add("Start [1] ");
        for (int i = 0; i < 120; i++) {
            parts.add("w" + i + " ");
        }
        parts.add("end [1].");
        when(streamSpec.chatResponse()).thenAnswer(inv -> Flux.fromIterable(parts).map(RagStreamWriterTest::text));
        RagStreamService streams = service(pool(4, 64), 512);

        List<BlockingSink> sinks = new ArrayList<>();
        for (int s = 0; s < 24; s++) {
            BlockingSink sink = BlockingSink.free();
            sinks.add(sink);
            streams.start(rag.prepare(USER, REPO, QUESTION), sink);
        }
        await().atMost(WAIT).until(() -> sinks.stream().allMatch(BlockingSink::ended));

        String expected = String.join("", parts);
        for (BlockingSink sink : sinks) {
            assertThat(sink.maxInFlight.get()).isEqualTo(1);           // never two writes at once per stream
            assertThat(sink.events.get(0)).isInstanceOf(RagStreamEvent.Meta.class);
            assertThat(sink.events.get(sink.events.size() - 1)).isInstanceOf(RagStreamEvent.Done.class);
            assertThat(sink.terminals()).isEqualTo(1);
            assertThat(sink.tokens()).isEqualTo(expected);
            assertThat(sink.completions.get()).isEqualTo(1);
        }
        assertThat(streams.activeStreams()).isZero();
    }

    @Test
    void clientThatFallsTooFarBehindGetsClientTooSlowAndTheProviderIsCancelled() {
        CountDownLatch release = gate();
        BlockingSink sink = new BlockingSink(release, e -> e instanceof RagStreamEvent.Meta);
        Sinks.Many<ChatResponse> upstream = Sinks.many().unicast().onBackpressureBuffer();
        PublisherProbe<ChatResponse> probe = PublisherProbe.of(upstream.asFlux());
        when(streamSpec.chatResponse()).thenReturn(probe.flux());
        RagStreamService streams = service(pool(1, 4), 3);

        streams.start(rag.prepare(USER, REPO, QUESTION), sink);
        upstream.tryEmitNext(text("Refunds [1] "));
        for (int i = 0; i < 10; i++) {
            upstream.tryEmitNext(text("word" + i + " "));
        }

        // Decided on the provider thread, without waiting for the stalled write.
        probe.assertWasCancelled();
        assertThat(streams.slowClientFailures()).isEqualTo(1);

        release.countDown();
        await().atMost(WAIT).until(sink::ended);

        assertThat(sink.events).hasSize(2);
        assertThat(sink.events.get(0)).isInstanceOf(RagStreamEvent.Meta.class);
        RagStreamEvent.Failure f = (RagStreamEvent.Failure) sink.events.get(1);
        assertThat(f.code()).isEqualTo("CLIENT_TOO_SLOW");
        assertThat(sink.events).noneMatch(e -> e instanceof RagStreamEvent.Done);
        assertThat(sink.completions.get()).isEqualTo(1);
        assertThat(streams.activeStreams()).isZero();

        time.advanceTimeBy(Duration.ofSeconds(200));                 // timers were disposed too
        assertThat(sink.events).hasSize(2);
    }

    @Test
    void clientTooSlowBeforeTheFirstWriteStartsStillReceivesMetaFirst() {
        // The writer task for meta is accepted but has not run yet (a busy writer pool);
        // the overflow happens with meta still undelivered in the buffer.
        ArrayDeque<Runnable> pendingWrites = new ArrayDeque<>();
        Executor deferred = pendingWrites::addLast;
        BlockingSink sink = BlockingSink.free();
        Sinks.Many<ChatResponse> upstream = Sinks.many().unicast().onBackpressureBuffer();
        PublisherProbe<ChatResponse> probe = PublisherProbe.of(upstream.asFlux());
        when(streamSpec.chatResponse()).thenReturn(probe.flux());
        RagStreamService streams = service(deferred, 3);

        streams.start(rag.prepare(USER, REPO, QUESTION), sink);
        upstream.tryEmitNext(text("Refunds [1] "));
        for (int i = 0; i < 10; i++) {
            upstream.tryEmitNext(text("word" + i + " "));
        }

        probe.assertWasCancelled();
        assertThat(streams.slowClientFailures()).isEqualTo(1);
        assertThat(sink.events).isEmpty();                             // nothing written yet

        while (!pendingWrites.isEmpty()) {
            pendingWrites.pollFirst().run();
        }

        assertThat(sink.events).hasSize(2);
        assertThat(sink.events.get(0)).isInstanceOf(RagStreamEvent.Meta.class);
        RagStreamEvent.Failure f = (RagStreamEvent.Failure) sink.events.get(1);
        assertThat(f.code()).isEqualTo("CLIENT_TOO_SLOW");
        assertThat(sink.events).noneMatch(e -> e instanceof RagStreamEvent.Token || e instanceof RagStreamEvent.Done);
        assertThat(sink.completions.get()).isEqualTo(1);
        assertThat(streams.activeStreams()).isZero();
    }

    @Test
    void writerPoolSaturationEndsTheStreamBeforeAnyProviderCall() {
        CountDownLatch release = gate();
        ThreadPoolExecutor writer = pool(1, 1);
        RagStreamService streams = service(writer, 512);
        when(streamSpec.chatResponse()).thenAnswer(inv -> Flux.just(text("ok [1].")));

        BlockingSink a = new BlockingSink(release, e -> e instanceof RagStreamEvent.Meta);   // occupies the thread
        streams.start(rag.prepare(USER, REPO, QUESTION), a);
        await().atMost(WAIT).until(() -> writer.getActiveCount() == 1);

        BlockingSink b = BlockingSink.free();                                                 // waits in the queue
        streams.start(rag.prepare(USER, REPO, QUESTION), b);

        PublisherProbe<ChatResponse> cProvider = PublisherProbe.of(Flux.just(text("never [1].")));
        when(streamSpec.chatResponse()).thenReturn(cProvider.flux());
        BlockingSink c = BlockingSink.free();                                                 // rejected
        streams.start(rag.prepare(USER, REPO, QUESTION), c);

        assertThat(streams.rejectedSchedules()).isEqualTo(1);
        assertThat(c.events).isEmpty();
        assertThat(c.completions.get()).isEqualTo(1);
        cProvider.assertWasNotSubscribed();

        release.countDown();
        await().atMost(WAIT).until(() -> a.ended() && b.ended());
        assertThat(a.events.get(a.events.size() - 1)).isInstanceOf(RagStreamEvent.Done.class);
        assertThat(b.events.get(b.events.size() - 1)).isInstanceOf(RagStreamEvent.Done.class);
        await().atMost(WAIT).until(() -> streams.activeStreams() == 0);
    }

    @Test
    void cancelDuringAStalledWriteReturnsImmediatelyAndReleasesEverything() {
        CountDownLatch release = gate();
        BlockingSink sink = new BlockingSink(release, e -> e instanceof RagStreamEvent.Meta);
        Sinks.Many<ChatResponse> upstream = Sinks.many().unicast().onBackpressureBuffer();
        PublisherProbe<ChatResponse> probe = PublisherProbe.of(upstream.asFlux());
        when(streamSpec.chatResponse()).thenReturn(probe.flux());
        RagStreamService streams = service(pool(1, 4), 512);

        RagStreamService.Handle h = streams.start(rag.prepare(USER, REPO, QUESTION), sink);
        upstream.tryEmitNext(text("Refunds [1] go "));

        assertTimeoutPreemptively(Duration.ofSeconds(1), h::cancel);
        probe.assertWasCancelled();
        assertThat(streams.activeStreams()).isZero();

        release.countDown();
        await().atMost(WAIT).until(() -> sink.events.size() == 1);   // the in-progress meta write finishes
        await().during(Duration.ofMillis(200)).atMost(WAIT).until(() -> sink.events.size() == 1);
        assertThat(sink.events.get(0)).isInstanceOf(RagStreamEvent.Meta.class);
        assertThat(sink.completions.get()).isZero();                  // transport already closed
    }

    @Test
    void heartbeatsDoNotPileUpBehindUndeliveredEvents() {
        CountDownLatch release = gate();
        BlockingSink sink = new BlockingSink(release, e -> e instanceof RagStreamEvent.Meta);
        Sinks.Many<ChatResponse> upstream = Sinks.many().unicast().onBackpressureBuffer();
        when(streamSpec.chatResponse()).thenReturn(upstream.asFlux());
        RagStreamService streams = service(pool(1, 4), 512);

        streams.start(rag.prepare(USER, REPO, QUESTION), sink);
        upstream.tryEmitNext(text("Refunds [1] go "));               // a token is now waiting
        time.advanceTimeBy(Duration.ofSeconds(25));                   // two heartbeat ticks

        release.countDown();
        // meta, the Phase I thinking and writing steps, the token: no heartbeat piled up behind them
        await().atMost(WAIT).until(() -> sink.events.size() >= 4);
        await().during(Duration.ofMillis(200)).atMost(WAIT).until(() -> sink.events.size() == 4);
        assertThat(sink.events).noneMatch(e -> e instanceof RagStreamEvent.Heartbeat);
    }

    @Test
    void shutdownFlushesTheTerminalEventAndDestroyStopsTheOwnedPool() {
        when(streamSpec.chatResponse()).thenReturn(Flux.never());
        RagStreamService streams = new RagStreamService(rag, new CitationExtractor(), RagStreamProperties.defaults());
        streams.start();
        BlockingSink open = BlockingSink.free();
        streams.start(rag.prepare(USER, REPO, QUESTION), open);
        await().atMost(WAIT).until(() -> open.events.size() >= 2);          // meta + the Phase I thinking step

        streams.stop();

        assertThat(open.events.get(open.events.size() - 1)).isInstanceOf(RagStreamEvent.Failure.class);
        assertThat(((RagStreamEvent.Failure) open.events.get(open.events.size() - 1)).code())
                .isEqualTo("SERVER_SHUTTING_DOWN");   // Phase I: after meta and the thinking step
        assertThat(open.completions.get()).isEqualTo(1);
        assertThat(streams.activeStreams()).isZero();

        streams.destroy();
        BlockingSink late = BlockingSink.free();
        streams.start(rag.prepare(USER, REPO, QUESTION), late);
        assertThat(late.completions.get()).isEqualTo(1);              // pool is gone: ended, nothing written
        assertThat(late.events).isEmpty();
        assertThat(streams.activeStreams()).isZero();
    }

    @Test
    void writerThreadsAreNamedAndBounded() {
        ThreadPoolExecutor p = RagStreamService.newWriterPool(RagStreamProperties.defaults());
        pools.add(p);
        assertThat(p.getMaximumPoolSize()).isEqualTo(RagStreamProperties.DEFAULT_WRITER_THREADS);
        assertThat(p.getQueue().remainingCapacity()).isEqualTo(RagStreamProperties.DEFAULT_WRITER_QUEUE_CAPACITY);
        assertThat(p.getRejectedExecutionHandler()).isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
    }
}
