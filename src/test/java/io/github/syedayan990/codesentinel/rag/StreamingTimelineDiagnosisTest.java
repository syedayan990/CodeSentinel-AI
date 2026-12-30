package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.budget.BudgetAdvisor;
import io.github.syedayan990.codesentinel.budget.RecordingLedger;
import io.github.syedayan990.codesentinel.guard.InputGuardAdvisor;
import io.github.syedayan990.codesentinel.guard.OutputGuardAdvisor;
import io.github.syedayan990.codesentinel.optimize.AnswerCache;
import io.github.syedayan990.codesentinel.optimize.ModelRouter;
import io.github.syedayan990.codesentinel.optimize.OptimizationProperties;
import io.github.syedayan990.codesentinel.optimize.ParallelRetrieval;
import io.github.syedayan990.codesentinel.optimize.RagOptimization;
import io.github.syedayan990.codesentinel.optimize.SymbolIndexTool;
import io.github.syedayan990.codesentinel.rag.api.RagStreamEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.SHA;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.props;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.repo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Regression test: a REAL-TIME timeline of /api/chat/stream's server side with the
 * PRODUCTION advisor chain (output guard, input guard, budget advisor on a real ChatClient) and the stream started
 * from admission, as the controller does. A fake model streams 2-6 character chunks every 20-40 ms (fixed seed); a
 * sink records the arrival time and size of every event. Asserts that text flows within a chunk or two of arriving,
 * in small pieces, and that the status steps arrive in order with counts only. Prints the numbers (sizes and
 * timings only).
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class StreamingTimelineDiagnosisTest {

    private static final long USER = 7L;
    private static final long REPO = 10L;

    @Mock private PermissionFilter permissionFilter;
    @Mock private EmbeddingModel embeddingModel;
    @Mock private HybridRetriever retriever;

    private ChatModel model;
    private volatile Flux<ChatResponse> modelOutput;
    private RagService rag;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        when(permissionFilter.requireIndexedRepo(USER, REPO)).thenReturn(repo(REPO, USER, "octo/shop", SHA));
        when(embeddingModel.embedForResponse(any(List.class))).thenReturn(new EmbeddingResponse(
                List.of(new Embedding(new float[1536], 0)),
                new EmbeddingResponseMetadata("text-embedding-3-small", new DefaultUsage(5, 0))));
        when(retriever.retrieve(eq(USER), eq(REPO), anyString(), any())).thenReturn(new RetrievalResult(List.of(
                new ScoredChunk(new RetrievedChunk(101, "src/gw/GatewayController.java", "GatewayController", "TYPE", 1, 40,
                        "class GatewayController { void forward() {} }", SHA), 0.03, 0.3, 1.0),
                new ScoredChunk(new RetrievedChunk(102, "src/an/AnalyticsConsumer.java", "AnalyticsConsumer", "TYPE", 1, 40,
                        "class AnalyticsConsumer { void consume() {} }", SHA), 0.03, 0.3, 1.0)),
                2, 0, 0.3, 0));

        model = mock(ChatModel.class);
        OpenAiChatOptions options = OpenAiChatOptions.builder().model("gpt-test").maxCompletionTokens(1000).build();
        when(model.getOptions()).thenReturn(options);
        when(model.getDefaultOptions()).thenReturn(options);
        when(model.stream(any(Prompt.class))).thenAnswer(inv -> modelOutput);

        RecordingLedger ledger = new RecordingLedger(600_000);
        // the production chain: guard advisors (as GuardrailConfiguration adds them) and the budget advisor
        ChatClient.Builder builder = ChatClient.builder(model).defaultAdvisors(new OutputGuardAdvisor(),
                new InputGuardAdvisor(), new BudgetAdvisor(ledger, props(24000).maxCompletionTokensCeiling()));
        OptimizationProperties p = new OptimizationProperties(true, null, null, null, null);
        RagOptimization optimization = new RagOptimization(p,
                new AnswerCache(mock(StringRedisTemplate.class), mock(JdbcTemplate.class), JsonMapper.builder().build(), p),
                new SymbolIndexTool(mock(JdbcTemplate.class)), new ModelRouter(p), new ParallelRetrieval(2));
        rag = new RagService(permissionFilter, embeddingModel, retriever, new PromptBuilder(props(24000)),
                new CitationExtractor(), new GroundingVerifier(new CitationExtractor()), props(24000), builder,
                ledger, optimization);
    }

    record Timed(long atMs, RagStreamEvent event) {
    }

    record Timeline(List<Timed> events, List<long[]> provider, long firstChunk, long firstToken, int maxPiece,
                    long maxHeld, int tokenEvents) {

        List<RagStreamEvent.Status> statuses() {
            return events.stream().map(Timed::event).filter(e -> e instanceof RagStreamEvent.Status)
                    .map(e -> (RagStreamEvent.Status) e).toList();
        }
    }

    /** Chunks of 2-6 characters with 20-40 ms gaps (fixed seed), each emission time recorded. */
    private Flux<ChatResponse> slowModel(String answer, List<long[]> providerLog, long t0, long firstDelayMs) {
        Random r = new Random(42);
        List<String> chunks = new ArrayList<>();
        List<Integer> delays = new ArrayList<>();
        for (int i = 0; i < answer.length(); ) {
            int n = Math.min(answer.length() - i, 2 + r.nextInt(5));
            chunks.add(answer.substring(i, i + n));
            delays.add(20 + r.nextInt(21));
            i += n;
        }
        int[] received = {0};
        return Flux.range(0, chunks.size()).concatMap(i -> Mono.just(chunks.get(i))
                .delayElement(Duration.ofMillis(i == 0 ? firstDelayMs : delays.get(i)))
                .doOnNext(c -> {
                    received[0] += c.length();
                    synchronized (providerLog) {
                        providerLog.add(new long[]{System.nanoTime() / 1_000_000 - t0, received[0]});
                    }
                })
                .map(c -> new ChatResponse(List.of(new Generation(new AssistantMessage(c))))));
    }

    private Timeline timeline(String label, String answer, String question, long firstDelayMs) throws Exception {
        List<Timed> events = new ArrayList<>();
        List<long[]> provider = new ArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        long t0 = System.nanoTime() / 1_000_000;
        modelOutput = slowModel(answer, provider, t0, firstDelayMs);
        RagStreamService.Sink sink = new RagStreamService.Sink() {
            @Override
            public void send(RagStreamEvent event) {
                synchronized (events) {
                    events.add(new Timed(System.nanoTime() / 1_000_000 - t0, event));
                }
            }

            @Override
            public void complete() {
                done.countDown();
            }
        };
        RagStreamService streams = new RagStreamService(rag, new CitationExtractor(),
                new RagStreamProperties(Duration.ofSeconds(30), Duration.ofSeconds(120), Duration.ofSeconds(10)),
                Schedulers.parallel(), Runnable::run, Runnable::run);
        streams.start(rag.admitStream(USER, REPO, question, List.of()), sink);
        assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();

        List<Timed> tokens;
        synchronized (events) {
            tokens = events.stream().filter(e -> e.event() instanceof RagStreamEvent.Token).toList();
        }
        long firstChunk = provider.get(0)[0];
        long firstToken = tokens.isEmpty() ? -1 : tokens.get(0).atMs();
        int maxPiece = 0;
        StringBuilder sizes = new StringBuilder();
        for (Timed t : tokens) {
            int len = ((RagStreamEvent.Token) t.event()).t().length();
            maxPiece = Math.max(maxPiece, len);
            if (sizes.length() < 300) {
                sizes.append(len).append(' ');
            }
        }
        long emitted = 0;
        long maxHeld = 0;
        int ti = 0;
        for (long[] p : provider) {
            while (ti < tokens.size() && tokens.get(ti).atMs() <= p[0]) {
                emitted += ((RagStreamEvent.Token) tokens.get(ti).event()).t().length();
                ti++;
            }
            maxHeld = Math.max(maxHeld, p[1] - emitted);
        }
        Timeline t = new Timeline(List.copyOf(events), provider, firstChunk, firstToken, maxPiece, maxHeld,
                tokens.size());
        System.out.printf("TIMELINE %-11s chars=%d chunks=%d firstStatus=%dms firstChunk=%dms firstToken=%dms "
                        + "(%dms after the first chunk) tokenEvents=%d maxPiece=%d maxHeldChars=%d statuses=%s%n"
                        + "  token sizes: %s%n",
                label, answer.length(), provider.size(), events.get(0).atMs(), firstChunk, firstToken,
                firstToken - firstChunk, tokens.size(), maxPiece, maxHeld,
                t.statuses().stream().map(RagStreamEvent.Status::stage).toList(), sizes);
        return t;
    }

    static final String OVERVIEW = """
            This repository is an API gateway with an analytics pipeline [1][2].

            ### Purpose
            It routes client requests to the backend services and records usage for analytics [1][2].

            ### Main components
            - **Gateway**: `GatewayController` forwards each request to its service [1].
            - **Analytics**: `AnalyticsConsumer` reads the usage events from Kafka [2].

            | Service | Role |
            |---|---|
            | gateway | routing [1] |
            | analytics | usage events [2] |

            Not shown in the indexed code: the alert rules.""";

    @Test
    void aMarkdownAnswerFlowsInSmallPiecesWithinAChunkOrTwoOfArriving() throws Exception {
        Timeline t = timeline("OVERVIEW", OVERVIEW, "explain this repo", 30);
        assertThat(t.firstToken() - t.firstChunk()).as("first text within ~3 chunks of arriving").isLessThan(250);
        assertThat(t.maxPiece()).as("no line- or sentence-sized bursts").isLessThanOrEqualTo(40);
        assertThat(t.maxHeld()).as("never more than ~40 received-but-unshown characters").isLessThanOrEqualTo(40);
        assertThat(t.tokenEvents()).isGreaterThan(OVERVIEW.length() / 12);
        // the final answer is exactly what was streamed
        RagStreamEvent.Done done = (RagStreamEvent.Done) t.events().get(t.events().size() - 1).event();
        String streamed = t.events().stream().map(Timed::event).filter(e -> e instanceof RagStreamEvent.Token)
                .map(e -> ((RagStreamEvent.Token) e).t()).reduce("", String::concat);
        assertThat(streamed).isEqualTo(done.answer());
    }

    @Test
    void aHeadingFirstAnswerIsNoLongerHeldUntilItsFirstCitation() throws Exception {
        Timeline t = timeline("HEADING-1ST", """
                ### Purpose
                The service accepts client traffic, applies the routing table and keeps a record of every call that \
                passes through it so later analysis is possible [1].

                ### Next
                More text follows here [2].""", "explain this repo", 30);
        assertThat(t.firstToken() - t.firstChunk()).as("first token within 250 ms of the first chunk").isLessThan(250);
        assertThat(t.maxPiece()).isLessThanOrEqualTo(40);
    }

    @Test
    void inlineCodeIsTheOnlyLongerHold() throws Exception {
        Timeline t = timeline("FLOW", """
                A request passes the gateway and ends in analytics [1][2].

                1. `GatewayController.forward` receives the request and calls the service [1].
                2. `AnalyticsConsumer.consume` reads the event and stores it [2].

                ```java
                class GatewayController { void forward() {} }
                ```""", "how does a request flow?", 30);
        assertThat(t.firstToken() - t.firstChunk()).isLessThan(250);
        assertThat(t.maxPiece()).as("an inline code span is released whole").isLessThanOrEqualTo(40);
    }

    @Test
    void theStatusStepsArriveInOrderWithCountsOnly() throws Exception {
        Timeline t = timeline("STEPS", OVERVIEW, "explain this repo", 30);
        List<RagStreamEvent.Status> s = t.statuses();
        assertThat(s).extracting(RagStreamEvent.Status::stage).containsExactly(
                RagStreamEvent.Status.UNDERSTANDING, RagStreamEvent.Status.SEARCHING, RagStreamEvent.Status.READING,
                RagStreamEvent.Status.THINKING, RagStreamEvent.Status.WRITING);
        assertThat(s.get(2).detail()).isEqualTo(new RagStreamEvent.Status.Detail(2, 2));
        assertThat(s).extracting(RagStreamEvent.Status::elapsedMs).isSorted();
        // understanding is the very first event, before any preparation result
        assertThat(t.events().get(0).event()).isEqualTo(s.get(0));
        // writing comes right before the first token
        int writing = t.events().stream().map(Timed::event).toList().indexOf(s.get(4));
        assertThat(t.events().get(writing + 1).event()).isInstanceOf(RagStreamEvent.Token.class);
        // counts only: no question, path, symbol or excerpt text in any status payload
        String json = JsonMapper.builder().build().writeValueAsString(s);
        assertThat(json).doesNotContain("explain", "repo", "src/", "Gateway", "Analytics", "class ");
    }

    @Test
    void aLongThinkingPhaseSendsAHeartbeatEverySecondAfterTwoSeconds() throws Exception {
        Timeline t = timeline("THINKING", "Short answer [1].", "explain this repo", 3_300);
        List<RagStreamEvent.Status> thinking = t.statuses().stream()
                .filter(st -> RagStreamEvent.Status.THINKING.equals(st.stage())).toList();
        assertThat(thinking).as("the step, then beats at ~2 s and ~3 s").hasSizeGreaterThanOrEqualTo(3);
        assertThat(thinking).extracting(RagStreamEvent.Status::elapsedMs).isSorted();
        assertThat(thinking.get(thinking.size() - 1).elapsedMs() - thinking.get(0).elapsedMs()).isGreaterThan(1_500);
        assertThat(t.statuses().get(t.statuses().size() - 1).stage()).isEqualTo(RagStreamEvent.Status.WRITING);
    }
}
