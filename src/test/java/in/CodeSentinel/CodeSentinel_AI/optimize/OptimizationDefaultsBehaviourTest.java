package in.CodeSentinel.CodeSentinel_AI.optimize;

import in.CodeSentinel.CodeSentinel_AI.budget.RecordingLedger;
import in.CodeSentinel.CodeSentinel_AI.observability.CodeSentinelMetrics;
import in.CodeSentinel.CodeSentinel_AI.rag.CitationExtractor;
import in.CodeSentinel.CodeSentinel_AI.rag.GroundingVerifier;
import in.CodeSentinel.CodeSentinel_AI.rag.HybridRetriever;
import in.CodeSentinel.CodeSentinel_AI.rag.PermissionFilter;
import in.CodeSentinel.CodeSentinel_AI.rag.PromptBuilder;
import in.CodeSentinel.CodeSentinel_AI.rag.QueryRewriter;
import in.CodeSentinel.CodeSentinel_AI.rag.RagProperties;
import in.CodeSentinel.CodeSentinel_AI.rag.RagService;
import in.CodeSentinel.CodeSentinel_AI.rag.RetrievalResult;
import in.CodeSentinel.CodeSentinel_AI.rag.RetrievedChunk;
import in.CodeSentinel.CodeSentinel_AI.rag.ScoredChunk;
import in.CodeSentinel.CodeSentinel_AI.rag.api.ChatAnswer;
import in.CodeSentinel.CodeSentinel_AI.rag.api.HistoryTurn;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.RagTraceFactory;
import in.CodeSentinel.CodeSentinel_AI.repos.Repo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.mockito.Mockito.lenient;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Answer-policy fix issue 10 + Phase E item 2: with the optimization defaults bound from the real application.yml
 * (exact cache, symbol index and parallel retrieval ON; semantic cache and router OFF), the real RagService still
 * behaves correctly for follow-ups (no cache lookup or store), overview questions (never a symbol-index answer) and
 * truncated answers (never stored). Mocked model / retrieval / Redis, scripted JDBC; no network, no database.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class OptimizationDefaultsBehaviourTest {

    private static final long USER = 7L;
    private static final long REPO = 10L;
    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
    private static final String GROUNDED = "Refunds go through `refundService.process` [1].";

    @Mock private PermissionFilter permissionFilter;
    @Mock private EmbeddingModel embeddingModel;
    @Mock private HybridRetriever retriever;
    @Mock private ChatClient.Builder chatClientBuilder;
    @Mock private ChatClient chatClient;
    @Mock private ChatClient.ChatClientRequestSpec requestSpec;
    @Mock private ChatClient.CallResponseSpec callSpec;

    private final Map<String, String> redisData = new HashMap<>();
    private ValueOperations<String, String> ops;
    private SymbolIndexToolTest.ScriptedJdbc jdbc;
    private RagService rag;

    /** app.optimization.* exactly as the application binds it from application.yml. */
    static OptimizationProperties fromApplicationYml() throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml"))
                .forEach(ps -> env.getPropertySources().addLast(ps));
        return Binder.get(env).bind("app.optimization", OptimizationProperties.class).get();
    }

    private void modelSays(String text, String finishReason) {
        Generation g = finishReason == null ? new Generation(new AssistantMessage(text))
                : new Generation(new AssistantMessage(text), ChatGenerationMetadata.builder().finishReason(finishReason).build());
        when(callSpec.chatResponse()).thenReturn(new ChatResponse(List.of(g)));
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        Repo repo = new Repo(USER, 555L, "octo/shop", "main", false);
        ReflectionTestUtils.setField(repo, "id", REPO);
        repo.markReady(SHA);
        when(permissionFilter.requireIndexedRepo(USER, REPO)).thenReturn(repo);
        when(embeddingModel.embedForResponse(any(List.class))).thenReturn(new EmbeddingResponse(
                List.of(new Embedding(new float[1536], 0)),
                new EmbeddingResponseMetadata("text-embedding-3-small", new DefaultUsage(5, 0))));
        RetrievalResult rr = new RetrievalResult(List.of(new ScoredChunk(new RetrievedChunk(101, "src/Refund.java",
                "Refund.apply", "METHOD", 10, 12, "void apply() {\n  refundService.process(order);\n}", SHA),
                0.03, 0.2, 1.0)), 1, 1, 0.2);
        when(retriever.retrieve(eq(USER), eq(REPO), anyString(), any())).thenReturn(rr);
        when(retriever.retrieve(eq(USER), eq(REPO), anyString(), any(), anyString())).thenReturn(rr);
        when(chatClientBuilder.build()).thenReturn(chatClient);
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        lenient().when(requestSpec.options(any())).thenReturn(requestSpec);   // Phase H: per-request options
        when(requestSpec.advisors(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callSpec);
        modelSays(GROUNDED, null);

        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(i -> redisData.get((String) i.getArgument(0)));
        doAnswer(i -> redisData.put(i.getArgument(0), i.getArgument(1))).when(ops)
                .set(anyString(), anyString(), any(Duration.class));
        jdbc = new SymbolIndexToolTest.ScriptedJdbc();
        jdbc.rowsBySql.put(SymbolIndexTool.LOOKUP, List.of(new SymbolIndexTool.Row("OwnerController", "CLASS", null,
                "src/main/java/o/OwnerController.java", 40, 210)));

        OptimizationProperties p = fromApplicationYml();
        RagOptimization optimization = new RagOptimization(p, new AnswerCache(redis, jdbc, JsonMapper.builder().build(), p),
                new SymbolIndexTool(jdbc), new ModelRouter(p), new ParallelRetrieval(2));
        RagProperties props = new RagProperties(40, 30, 12, 60, 0.8, 36000);
        rag = new RagService(permissionFilter, embeddingModel, retriever, new PromptBuilder(props),
                new CitationExtractor(), new GroundingVerifier(new CitationExtractor()), props, chatClientBuilder,
                new RecordingLedger(600_000), optimization, CodeSentinelMetrics.NOOP, RagTraceFactory.DISABLED,
                QueryRewriter.DISABLED);
    }

    @Test
    void theApplicationYmlDefaultsAreTheSafeSet() throws Exception {
        OptimizationProperties p = fromApplicationYml();
        assertThat(p.exactCacheOn()).isTrue();
        assertThat(p.symbolIndexOn()).isTrue();
        assertThat(p.parallelRetrievalOn()).isTrue();
        assertThat(p.semanticCacheOn()).isFalse();
        assertThat(p.modelRoutingOn()).isFalse();
        assertThat(p.cache().onlyGrounded()).isTrue();
    }

    @Test
    void aFirstQuestionIsCachedAndServedAndUsesParallelRetrieval() {
        String q = "How does Refund apply a refund?";
        assertThat(rag.ask(USER, REPO, q).answeredBy()).isEqualTo(ChatAnswer.BY_LLM);
        verify(retriever).startLexical(any(), eq(USER), eq(REPO), eq(q));
        assertThat(redisData).hasSize(1);
        assertThat(rag.ask(USER, REPO, q).answeredBy()).isEqualTo(ChatAnswer.BY_CACHE);
    }

    @Test
    void aPureLocationQuestionIsAnsweredByTheSymbolIndex() {
        ChatAnswer a = rag.ask(USER, REPO, "Where is OwnerController?");
        assertThat(a.answeredBy()).isEqualTo(ChatAnswer.BY_SYMBOL_INDEX);
        assertThat(a.llmCalled()).isFalse();
    }

    @Test
    void aFollowUpNeverLooksUpOrFillsTheCacheEvenForACachedWording() {
        String q = "How does Refund apply a refund?";
        rag.ask(USER, REPO, q);                                         // cached now
        assertThat(redisData).hasSize(1);
        clearInvocations(ops, retriever);
        List<HistoryTurn> history = List.of(new HistoryTurn("What is Refund?", "Refund is a class [1]."));

        ChatAnswer followUp = rag.ask(USER, REPO, q, history);

        assertThat(followUp.answeredBy()).isEqualTo(ChatAnswer.BY_LLM);
        verify(ops, never()).get(anyString());                          // no lookup
        verify(ops, never()).set(anyString(), anyString(), any(Duration.class));   // no store
        assertThat(redisData).hasSize(1);
        // parallel retrieval still runs, on the previous + current question
        verify(retriever).startLexical(any(), eq(USER), eq(REPO), eq("What is Refund? " + q), eq(q));
    }

    @Test
    void overviewQuestionsAreNeverAnsweredByTheSymbolIndex() {
        for (String q : List.of("explain this repo", "project kya karta hai", "where is the setup?",
                "find the project structure")) {
            ChatAnswer a = rag.ask(USER, REPO, q);
            assertThat(a.answeredBy()).as(q).isNotEqualTo(ChatAnswer.BY_SYMBOL_INDEX);
            assertThat(a.llmCalled()).as(q).isTrue();
        }
        assertThat(jdbc.sqls).doesNotContain(SymbolIndexTool.LOOKUP, SymbolIndexTool.LOOKUP_IGNORE_CASE);
    }

    @Test
    void aTruncatedAnswerIsNeverStored() {
        modelSays(GROUNDED, "LENGTH");
        String q = "How does Refund apply a refund?";

        ChatAnswer a = rag.ask(USER, REPO, q);

        assertThat(a.truncated()).isTrue();
        assertThat(a.grounded()).isTrue();                               // would otherwise be cacheable
        assertThat(redisData).isEmpty();
        modelSays(GROUNDED, null);
        assertThat(rag.ask(USER, REPO, q).answeredBy()).as("asked again: the model, not a cached partial answer")
                .isEqualTo(ChatAnswer.BY_LLM);
        verify(retriever, org.mockito.Mockito.times(2)).startLexical(any(), anyLong(), anyLong(), anyString());
    }
}
