package in.CodeSentinel.CodeSentinel_AI.rag;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import in.CodeSentinel.CodeSentinel_AI.rag.api.ChatAnswer;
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
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponse;
import reactor.core.publisher.Flux;
import reactor.test.scheduler.VirtualTimeScheduler;

import java.time.Duration;
import java.util.List;

import static org.mockito.Mockito.lenient;
import static in.CodeSentinel.CodeSentinel_AI.rag.RagTestFixtures.SHA;
import static in.CodeSentinel.CodeSentinel_AI.rag.RagTestFixtures.chunk;
import static in.CodeSentinel.CodeSentinel_AI.rag.RagTestFixtures.props;
import static in.CodeSentinel.CodeSentinel_AI.rag.RagTestFixtures.repo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Part 10 Phase 1: {@code answeredBy} through the real {@link RagService} and {@link RagStreamService}, blocking and
 * streamed, with the event order, the single terminal event and the stream outcome label unchanged. Mocked model
 * and retrieval; no OpenAI, PostgreSQL or Redis.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RagAnsweredByStreamTest {

    private static final long USER = 7L;
    private static final long REPO = 10L;
    private static final String QUESTION = "How are refunds processed?";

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
    private ListAppender<ILoggingEvent> logs;
    private Logger streamLogger;

    @BeforeEach
    void setUp() {
        when(chatClientBuilder.build()).thenReturn(chatClient);
        rag = new RagService(permissionFilter, embeddingModel, retriever, new PromptBuilder(props(24000)),
                new CitationExtractor(), new GroundingVerifier(new CitationExtractor()), props(24000),
                chatClientBuilder);
        time = VirtualTimeScheduler.create();
        streams = new RagStreamService(rag, new CitationExtractor(),
                new RagStreamProperties(Duration.ofSeconds(30), Duration.ofSeconds(120), Duration.ofSeconds(10)),
                time);
        Repo repo = repo(REPO, USER, "octo/shop", SHA);
        when(permissionFilter.requireIndexedRepo(USER, REPO)).thenReturn(repo);
        when(embeddingModel.embedForResponse(List.of(QUESTION)))
                .thenReturn(new EmbeddingResponse(List.of(new Embedding(new float[1536], 0))));
        when(retriever.retrieve(eq(USER), eq(REPO), eq(QUESTION), any())).thenReturn(new RetrievalResult(List.of(
                new ScoredChunk(chunk(101, "src/Refund.java", "Refund.apply",
                        "void apply() { refundService.process(order); }"), 0.03, 0.2, 1.0)), 1, 1, 0.2));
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

    private static ChatResponse text(String t) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(t))));
    }

    private String outcomeLog() {
        return logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.startsWith("RAG stream requestId=")).findFirst().orElse("");
    }

    @Test
    void aGeneratedAnswerIsAnsweredByTheLlmOnBothEndpointsWithTheStreamShapeUnchanged() {
        when(callSpec.chatResponse()).thenReturn(text("Refunds go through `Refund.apply` [1]."));
        assertThat(rag.ask(USER, REPO, QUESTION).answeredBy()).isEqualTo(ChatAnswer.BY_LLM);

        when(streamSpec.chatResponse()).thenReturn(Flux.just(text("Refunds go through "),
                text("`Refund.apply` [1].")));
        RagStreamServiceTest.RecordingSink sink = new RagStreamServiceTest.RecordingSink();
        streams.start(rag.prepare(USER, REPO, QUESTION), sink);

        // meta first, tokens, exactly one terminal done event, last; completed once
        assertThat(sink.events.get(0)).isInstanceOf(RagStreamEvent.Meta.class);
        assertThat(sink.events.stream().filter(e -> e instanceof RagStreamEvent.Done
                || e instanceof RagStreamEvent.Failure)).hasSize(1);
        assertThat(sink.events.get(sink.events.size() - 1)).isInstanceOf(RagStreamEvent.Done.class);
        assertThat(sink.tokenEvents()).isPositive();
        assertThat(sink.completions).isEqualTo(1);
        RagStreamEvent.Done done = sink.done();
        assertThat(done.answeredBy()).isEqualTo("llm");
        assertThat(done.answer()).isEqualTo(sink.tokens());
        assertThat(outcomeLog()).contains("outcome=done");
    }

    @Test
    void aNotFoundGateAnswerIsAnsweredByTheGateOnBothEndpointsWithTheSameStreamShapeAndLabel() {
        when(retriever.retrieve(anyLong(), anyLong(), anyString(), any()))
                .thenReturn(new RetrievalResult(List.of(), 0, 0, null));
        ChatAnswer blocking = rag.ask(USER, REPO, QUESTION);
        assertThat(blocking.answeredBy()).isEqualTo(ChatAnswer.BY_NOT_FOUND_GATE);
        assertThat(blocking.llmCalled()).isFalse();

        RagStreamServiceTest.RecordingSink sink = new RagStreamServiceTest.RecordingSink();
        streams.start(rag.prepare(USER, REPO, QUESTION), sink);

        // exactly meta then done, as before Part 10; no model call
        assertThat(sink.events).hasSize(2);
        assertThat(sink.events.get(0)).isInstanceOf(RagStreamEvent.Meta.class);
        RagStreamEvent.Done done = sink.done();
        assertThat(done.answeredBy()).isEqualTo("not_found_gate");
        assertThat(done.found()).isFalse();
        assertThat(done.answer()).isEqualTo(ChatAnswer.NOT_FOUND_MESSAGE);
        assertThat(sink.completions).isEqualTo(1);
        // the stream outcome label is the same string as before Part 10
        assertThat(outcomeLog()).contains("outcome=not_found_gate");
        verifyNoInteractions(chatClient);
    }
}
