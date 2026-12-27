package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.budget.RecordingLedger;
import in.CodeSentinel.CodeSentinel_AI.observability.CodeSentinelMetrics;
import in.CodeSentinel.CodeSentinel_AI.observability.ObservabilityProperties;
import in.CodeSentinel.CodeSentinel_AI.optimize.AnswerCache;
import in.CodeSentinel.CodeSentinel_AI.optimize.ModelRouter;
import in.CodeSentinel.CodeSentinel_AI.optimize.OptimizationProperties;
import in.CodeSentinel.CodeSentinel_AI.optimize.ParallelRetrieval;
import in.CodeSentinel.CodeSentinel_AI.optimize.RagOptimization;
import in.CodeSentinel.CodeSentinel_AI.optimize.SymbolIndexTool;
import in.CodeSentinel.CodeSentinel_AI.rag.api.ChatAnswer;
import in.CodeSentinel.CodeSentinel_AI.rag.api.Citation;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.CandidateRef;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.RagTraceFactory;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.RecordingRagTrace;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.TraceTypes;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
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
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.mockito.Mockito.lenient;
import static in.CodeSentinel.CodeSentinel_AI.rag.RagTestFixtures.SHA;
import static in.CodeSentinel.CodeSentinel_AI.rag.RagTestFixtures.repo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Requirement B (answer-policy fix issue 4): an overview answer citing the synthetic repository map (id -1) goes
 * through the REAL finalizeAnswer, development trace, metrics and answer cache without errors, and the id -1 never
 * reaches a database (ChunkStore is not on this path; the semantic cache's JDBC is never touched; the cached JSON and
 * the trace carry no id). Mocked model, retrieval and Redis; no network.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RepoMapAnswerPathTest {

    private static final long USER = 7L;
    private static final long REPO = 10L;
    private static final String QUESTION = "explain this repo";
    private static final String MAP_TEXT = """
            Repository map (generated from the index)
            package com.shop
              CLASS ShopApplication @SpringBootApplication
            package com.shop.refund
              CLASS RefundController @RestController
            Indexed non-Java files:
              README.md""";
    private static final String ANSWER = """
            This repository is organised in these packages:
            - The application class is `ShopApplication` [1].
            - Refunds are handled by `RefundController` [1], which calls `refundService.process` [2].
            Not shown in the indexed code: how deployments are configured.""";

    @Mock private PermissionFilter permissionFilter;
    @Mock private EmbeddingModel embeddingModel;
    @Mock private HybridRetriever retriever;
    @Mock private ChatClient.Builder chatClientBuilder;
    @Mock private ChatClient chatClient;
    @Mock private ChatClient.ChatClientRequestSpec requestSpec;
    @Mock private ChatClient.CallResponseSpec callSpec;

    private final Map<String, String> redisData = new HashMap<>();
    private StringRedisTemplate redis;
    private JdbcTemplate jdbc;
    private final List<RecordingRagTrace.TraceSnapshot> traces = new CopyOnWriteArrayList<>();
    private SimpleMeterRegistry registry;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        when(chatClientBuilder.build()).thenReturn(chatClient);
        when(permissionFilter.requireIndexedRepo(USER, REPO)).thenReturn(repo(REPO, USER, "octo/shop", SHA));
        when(embeddingModel.embedForResponse(any(List.class))).thenReturn(new EmbeddingResponse(
                List.of(new Embedding(new float[1536], 0)),
                new EmbeddingResponseMetadata("text-embedding-3-small", new DefaultUsage(5, 0))));
        when(retriever.retrieve(eq(USER), eq(REPO), anyString(), any())).thenReturn(new RetrievalResult(List.of(
                RepoMapBuilder.scored(MAP_TEXT),
                new ScoredChunk(new RetrievedChunk(101, "src/main/java/com/shop/refund/RefundController.java",
                        "RefundController.refund", "METHOD", 20, 24,
                        "void refund(Order o) {\n  refundService.process(o);\n}", SHA), 0.03, 0.9, 1.0)),
                1, 0, 0.9, 0));
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        lenient().when(requestSpec.options(any())).thenReturn(requestSpec);   // Phase H: per-request options
        when(requestSpec.advisors(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callSpec);
        when(callSpec.chatResponse()).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage(ANSWER)))));

        redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(i -> redisData.get((String) i.getArgument(0)));
        doAnswer(i -> redisData.put(i.getArgument(0), i.getArgument(1))).when(ops)
                .set(anyString(), anyString(), any(Duration.class));
        jdbc = mock(JdbcTemplate.class);
        registry = new SimpleMeterRegistry();
    }

    private RagService rag() {
        OptimizationProperties p = new OptimizationProperties(true,
                new OptimizationProperties.Cache(true, true, null, null, null, null), null, null, null);
        RagOptimization optimization = new RagOptimization(p,
                new AnswerCache(redis, jdbc, JsonMapper.builder().build(), p), new SymbolIndexTool(jdbc),
                new ModelRouter(p), new ParallelRetrieval(2));
        return new RagService(permissionFilter, embeddingModel, retriever,
                new PromptBuilder(RagTestFixtures.props(24000)), new CitationExtractor(),
                new GroundingVerifier(new CitationExtractor()), RagTestFixtures.props(24000), chatClientBuilder,
                new RecordingLedger(200_000), optimization,
                new CodeSentinelMetrics(registry, ObservabilityProperties.defaults()),
                RagTraceFactory.recordingTo(traces::add));
    }

    @Test
    void anOverviewAnswerCitingTheMapIsFinalizedTracedCountedAndCachedWithoutUsingIdMinusOne() {
        RagService rag = rag();

        ChatAnswer first = rag.ask(USER, REPO, QUESTION);

        // finalizeAnswer: found, grounded (map identifiers are evidence when [1] is cited), map citation has no URL
        assertThat(first.found()).isTrue();
        assertThat(first.answeredBy()).isEqualTo(ChatAnswer.BY_LLM);
        assertThat(first.answer()).endsWith("Not shown in the indexed code: how deployments are configured.");
        assertThat(first.citations()).hasSize(2);
        Citation map = first.citations().get(0);
        assertThat(map).isEqualTo(Citation.repositoryMap(1));
        assertThat(map.url()).isNull();
        assertThat(map.filePath()).isEqualTo("repository-map");
        assertThat(Citation.isRepositoryMap(map)).isTrue();
        assertThat(first.citations().get(1).url())
                .isEqualTo("https://github.com/octo/shop/blob/" + SHA
                        + "/src/main/java/com/shop/refund/RefundController.java#L20-L24");
        assertThat(first.retrieval().excerptsSent()).isEqualTo(2);

        // trace: one event, the map is a path/line reference only (no id), gate reason OVERVIEW
        assertThat(traces).hasSize(1);
        RecordingRagTrace.TraceSnapshot t = traces.get(0);
        assertThat(t.outcome()).isEqualTo(TraceTypes.Outcome.COMPLETED);
        assertThat(t.gateReason()).isEqualTo("OVERVIEW");
        assertThat(t.sentExcerpts()).extracting(CandidateRef::path).containsExactly("repository-map",
                "src/main/java/com/shop/refund/RefundController.java");
        assertThat(t.sentExcerpts().get(0).startLine()).isZero();

        // metrics: counted by route only
        assertThat(registry.find(CodeSentinelMetrics.CHAT_ANSWERS).counter()).isNotNull();

        // cache: stored (it also cites a real file), without the synthetic id, and served unchanged
        assertThat(first.grounded()).as("fixture answer must be grounded to be cached").isTrue();
        assertThat(redisData).hasSize(1);
        assertThat(redisData.values().iterator().next()).contains("repository-map").doesNotContain("\"id\":-1");
        ChatAnswer second = rag.ask(USER, REPO, QUESTION);
        assertThat(second.answeredBy()).isEqualTo(ChatAnswer.BY_CACHE);
        assertThat(second.citations()).isEqualTo(first.citations());
        verify(chatClient, times(1)).prompt();

        // no JDBC at all on this path (semantic cache is skipped for a question without identifiers)
        verifyNoInteractions(jdbc);
    }

    @Test
    void anAnswerCitingOnlyTheMapIsNotCached() {
        when(callSpec.chatResponse()).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage(
                "The application class is `ShopApplication` [1].")))));

        ChatAnswer a = rag().ask(USER, REPO, QUESTION);

        assertThat(a.found()).isTrue();
        assertThat(a.citations()).containsExactly(Citation.repositoryMap(1));
        assertThat(redisData).as("the cache needs at least one real file citation").isEmpty();
    }
}
