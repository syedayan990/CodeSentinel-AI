package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.budget.BudgetAdvisor;
import in.CodeSentinel.CodeSentinel_AI.budget.RecordingLedger;
import in.CodeSentinel.CodeSentinel_AI.optimize.AnswerCache;
import in.CodeSentinel.CodeSentinel_AI.optimize.ModelRouter;
import in.CodeSentinel.CodeSentinel_AI.optimize.OptimizationProperties;
import in.CodeSentinel.CodeSentinel_AI.optimize.ParallelRetrieval;
import in.CodeSentinel.CodeSentinel_AI.optimize.RagOptimization;
import in.CodeSentinel.CodeSentinel_AI.optimize.RouterAdvisor;
import in.CodeSentinel.CodeSentinel_AI.optimize.SymbolIndexTool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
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
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static in.CodeSentinel.CodeSentinel_AI.rag.RagTestFixtures.SHA;
import static in.CodeSentinel.CodeSentinel_AI.rag.RagTestFixtures.repo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Requirement 2 of Phase C (issue 7): the RAG answer's {@code max_completion_tokens} and {@code reasoning_effort}
 * reach the provider identically on /api/chat (call) and /api/chat/stream (stream), and never override the model:
 * the configured default model stays, and a route chosen by {@link RouterAdvisor} still wins. Uses a REAL
 * {@link ChatClient} (with the real RouterAdvisor and BudgetAdvisor / RequestFeatureGuard) over a mocked
 * {@link ChatModel} that captures the exact {@link Prompt}; no network.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RagChatOptionsTest {

    private static final long USER = 7L;
    private static final long REPO = 10L;
    private static final String DEFAULT_MODEL = "gpt-5.4-mini";
    private static final String CHEAP = "cheap-model-a";
    private static final String ROUTED_QUESTION = "Which class processes refunds?";          // a look-up
    // Phase H: a GENERAL question (a FLOW question would now get the deep cap and effort, see answerShapeOptions...)
    private static final String UNROUTED_QUESTION = "Does the refund service log anything?";

    @Mock private PermissionFilter permissionFilter;
    @Mock private EmbeddingModel embeddingModel;
    @Mock private HybridRetriever retriever;
    @Mock private ChatModel chatModel;

    private RecordingLedger ledger;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        when(permissionFilter.requireIndexedRepo(USER, REPO)).thenReturn(repo(REPO, USER, "octo/shop", SHA));
        when(embeddingModel.embedForResponse(any(List.class))).thenReturn(new EmbeddingResponse(
                List.of(new Embedding(new float[1536], 0)),
                new EmbeddingResponseMetadata("text-embedding-3-small", new DefaultUsage(5, 0))));
        when(retriever.retrieve(eq(USER), eq(REPO), anyString(), any())).thenReturn(new RetrievalResult(List.of(
                new ScoredChunk(new RetrievedChunk(101, "src/Refund.java", "Refund.apply", "METHOD", 10, 12,
                        "void apply() {\n  refundService.process(order);\n}", SHA), 0.03, 0.2, 1.0)),
                1, 0, 0.2, 0));
        // the model's own options (as spring.ai.openai.chat.* configures them): model and a smaller output cap.
        // ChatClient 2.1 starts every request from chatModel.getOptions().mutate() and applies only what the
        // client's default options SET on top of it.
        OpenAiChatOptions modelOptions = OpenAiChatOptions.builder().model(DEFAULT_MODEL).maxCompletionTokens(1000).build();
        when(chatModel.getOptions()).thenReturn(modelOptions);
        when(chatModel.getDefaultOptions()).thenReturn(modelOptions);
        ChatResponse reply = new ChatResponse(List.of(new Generation(new AssistantMessage(
                "Refunds go through `refundService.process` [1]."))),
                ChatResponseMetadata.builder().model(DEFAULT_MODEL).usage(new DefaultUsage(100, 20)).build());
        when(chatModel.call(any(Prompt.class))).thenReturn(reply);
        when(chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(reply));
        ledger = new RecordingLedger(600_000);
    }

    private RagService rag(boolean routing) {
        // Phase H: the production wiring: the budget's configured maximum is the larger of the two answer caps
        return rag(routing, RagTestFixtures.props(24000).maxCompletionTokensCeiling());
    }

    private RagService rag(boolean routing, int budgetMaximum) {
        return rag(routing, budgetMaximum, RagTestFixtures.props(24000));
    }

    private RagService rag(boolean routing, int budgetMaximum, RagProperties ragProps) {
        OptimizationProperties p = new OptimizationProperties(true, null, null,
                routing ? new OptimizationProperties.Router(true, CHEAP, null, List.of(CHEAP)) : null, null);
        ChatClient.Builder builder = ChatClient.builder(chatModel)
                .defaultAdvisors(new BudgetAdvisor(ledger, budgetMaximum),
                        new RouterAdvisor(p));
        RagOptimization optimization = new RagOptimization(p,
                new AnswerCache(mock(StringRedisTemplate.class), mock(JdbcTemplate.class), JsonMapper.builder().build(), p),
                new SymbolIndexTool(mock(JdbcTemplate.class)), new ModelRouter(p), new ParallelRetrieval(2));
        return new RagService(permissionFilter, embeddingModel, retriever, new PromptBuilder(ragProps),
                new CitationExtractor(), new GroundingVerifier(new CitationExtractor()), ragProps,
                builder, ledger, optimization);
    }

    private static OpenAiChatOptions sent(ArgumentCaptor<Prompt> captor) {
        assertThat(captor.getValue().getOptions()).isInstanceOf(OpenAiChatOptions.class);
        return (OpenAiChatOptions) captor.getValue().getOptions();
    }

    private OpenAiChatOptions viaCall(RagService rag, String question) {
        assertThat(rag.ask(USER, REPO, question).found()).isTrue();
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(prompt.capture());
        return sent(prompt);
    }

    private OpenAiChatOptions viaStream(RagService rag, String question) {
        RagService.Prepared prepared = rag.prepare(USER, REPO, question);
        rag.streamGeneration(prepared).blockLast();
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).stream(prompt.capture());
        return sent(prompt);
    }

    @Test
    void bothEndpointsSendTheAnswerCapAndReasoningEffortAndKeepTheConfiguredModel() {
        RagService rag = rag(false);

        OpenAiChatOptions call = viaCall(rag, UNROUTED_QUESTION);
        OpenAiChatOptions stream = viaStream(rag, UNROUTED_QUESTION);

        for (OpenAiChatOptions o : List.of(call, stream)) {
            assertThat(o.getMaxCompletionTokens()).isEqualTo(2500);     // app.rag.max-completion-tokens, not 1000
            assertThat(o.getReasoningEffort()).isEqualTo("low");
            assertThat(o.getModel()).isEqualTo(DEFAULT_MODEL);           // never overridden by the RAG options
        }
        assertThat(stream.getMaxCompletionTokens()).isEqualTo(call.getMaxCompletionTokens());
        assertThat(stream.getReasoningEffort()).isEqualTo(call.getReasoningEffort());
        // the budget reserved the same output cap it allows (RequestFeatureGuard accepted reasoning_effort)
        assertThat(ledger.reservations).isNotEmpty();
    }

    @Test
    void aRouteChosenByRouterAdvisorStillWinsOnBothEndpoints() {
        RagService rag = rag(true);

        OpenAiChatOptions call = viaCall(rag, ROUTED_QUESTION);
        OpenAiChatOptions stream = viaStream(rag, ROUTED_QUESTION);

        for (OpenAiChatOptions o : List.of(call, stream)) {
            assertThat(o.getModel()).isEqualTo(CHEAP);
            assertThat(o.getMaxCompletionTokens()).isEqualTo(2500);
            assertThat(o.getReasoningEffort()).isEqualTo("low");
        }
    }

    @Test
    void anEmptyReasoningEffortIsNotSentAndTheCapFollowsConfiguration() {
        // Note: OpenAiChatOptions.builder().build() fills in a library default model ("gpt-5-mini"); that is why
        // the RAG options are applied as a builder through ChatClient (which applies only the fields set), and are
        // checked here as the provider would receive them, never via build() alone.
        RagProperties custom = new RagProperties(20, 20, 8, 60, 0.6, 24000, null, null, 1200, "");
        ChatClient.builder(chatModel).defaultOptions(RagService.chatOptions(custom)).build()
                .prompt().user("q").call().chatResponse();
        OpenAiChatOptions o = capturedCallOptions();
        assertThat(o.getMaxCompletionTokens()).isEqualTo(1200);
        assertThat(o.getReasoningEffort()).as("empty = not sent").isNull();
        assertThat(o.getModel()).as("the configured model, not the builder's library default").isEqualTo(DEFAULT_MODEL);
    }

    private OpenAiChatOptions capturedCallOptions() {
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(prompt.capture());
        return sent(prompt);
    }

    // ------------------------------------------------------------------ Phase H: options by question type

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', value = {
            "explain this repo                         | OVERVIEW | 3500 | medium",
            "How does the refund flow work end to end? | FLOW     | 3500 | medium",
            "Why is the refund service needed?         | WHY      | 3500 | medium",
            "List all refund handlers                  | LIST     | 2500 | low",
            "Where is the refund processed?            | LOOKUP   | 2500 | low",
            "Does the refund service log anything?     | GENERAL  | 2500 | low"
    })
    void answerShapeOptionsReachTheProviderIdenticallyOnBothEndpoints(String question, QuestionIntent.Type type,
                                                                      int cap, String effort) {
        assertThat(QuestionIntent.type(question)).isEqualTo(type);
        RagService rag = rag(false);

        OpenAiChatOptions call = viaCall(rag, question);
        Prompt callPrompt = capturedCallPrompt();
        OpenAiChatOptions stream = viaStream(rag, question);

        for (OpenAiChatOptions o : List.of(call, stream)) {
            assertThat(o.getMaxCompletionTokens()).as(type + " cap").isEqualTo(cap);
            assertThat(o.getReasoningEffort()).as(type + " effort").isEqualTo(effort);
            assertThat(o.getModel()).as("never the builder's default model").isEqualTo(DEFAULT_MODEL);
        }
        // the budget reserved the request's FULL own cap (input upper bound + cap), for the call and the stream
        // reservations: [embedding, chat] for the call, then the same for the stream
        assertThat(ledger.reservations).hasSize(4);
        assertThat(ledger.reservations.get(3).tokens()).isEqualTo(ledger.reservations.get(1).tokens());
        assertThat(ledger.reservations.get(1).tokens()).isEqualTo(
                in.CodeSentinel.CodeSentinel_AI.budget.TokenEstimates.upperBound(callPrompt.getInstructions(), List.of(), cap));
    }

    @Test
    void aDeepRouteStillKeepsTheRoutedModel() {
        RagService rag = rag(true);
        OpenAiChatOptions o = viaCall(rag, "How does the refund flow work end to end?");
        assertThat(o.getMaxCompletionTokens()).isEqualTo(3500);
        assertThat(o.getModel()).as("routing decides the model, the shape only the cap and effort")
                .isIn(DEFAULT_MODEL, CHEAP);
    }

    @Test
    void aBudgetWhoseMaximumIsOnlyTheOrdinaryCapStillRefusesADeepRequest() {
        // the guard is not loosened beyond the configured maximum: with 2500 a 3500-token request is refused
        RagService rag = rag(false, RagProperties.DEFAULT_MAX_COMPLETION_TOKENS);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> rag.ask(USER, REPO, "Why is the refund service needed?"))
                .isInstanceOf(in.CodeSentinel.CodeSentinel_AI.budget.UnaccountedRequestFeatureException.class);
        org.mockito.Mockito.verify(chatModel, org.mockito.Mockito.never()).call(any(Prompt.class));
    }

    @Test
    void anEmptyDeepReasoningEffortIsNotSentAndDoesNotFallBackToTheOrdinaryEffort() {
        RagProperties custom = new RagProperties(20, 20, 8, 60, 0.6, 24000, null, null, 2500, "low", null, 3000, "");
        ChatClient.builder(chatModel).build().prompt().user("q")
                .options(RagService.chatOptions(custom, QuestionIntent.Type.WHY)).call().chatResponse();
        OpenAiChatOptions o = capturedCallOptions();
        assertThat(o.getMaxCompletionTokens()).isEqualTo(3000);
        assertThat(o.getReasoningEffort()).as("empty = not sent, not 'low'").isNull();
        assertThat(o.getModel()).isEqualTo(DEFAULT_MODEL);
    }

    private Prompt capturedCallPrompt() {
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(prompt.capture());
        return prompt.getValue();
    }

    // ------------------------------------------------------------------ Phase I: optional deep model

    private static final RagProperties WITH_DEEP_MODEL = new RagProperties(20, 20, 8, 60, 0.6, 24000, null, null, null,
            null, null, null, null, null, null, "gpt-5.4");

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', value = {
            "explain this repo                         | gpt-5.4",
            "How does the refund flow work end to end? | gpt-5.4",
            "Why is the refund service needed?         | gpt-5.4",
            "List all refund handlers                  | gpt-5.4-mini",
            "Where is the refund processed?            | gpt-5.4-mini",
            "Does the refund service log anything?     | gpt-5.4-mini"
    })
    void aConfiguredDeepModelIsUsedForOverviewFlowAndWhyOnlyOnBothEndpoints(String question, String model) {
        RagService rag = rag(false, WITH_DEEP_MODEL.maxCompletionTokensCeiling(), WITH_DEEP_MODEL);
        OpenAiChatOptions call = viaCall(rag, question);
        OpenAiChatOptions stream = viaStream(rag, question);
        assertThat(call.getModel()).as(question).isEqualTo(model);
        assertThat(stream.getModel()).as(question).isEqualTo(model);
        assertThat(call.getMaxCompletionTokens()).isEqualTo(stream.getMaxCompletionTokens());
    }

    @Test
    void theRouterNeverOverridesAnExplicitDeepModel() {
        // routing on: a deep answer keeps the deep model, no route is applied to it
        RagService rag = rag(true, WITH_DEEP_MODEL.maxCompletionTokensCeiling(), WITH_DEEP_MODEL);
        OpenAiChatOptions o = viaCall(rag, "Why is the refund service needed?");
        assertThat(o.getModel()).isEqualTo("gpt-5.4");
        assertThat(RagService.deepModelFor(WITH_DEEP_MODEL, QuestionIntent.Type.WHY)).isEqualTo("gpt-5.4");
        assertThat(RagService.deepModelFor(WITH_DEEP_MODEL, QuestionIntent.Type.LOOKUP)).isNull();
        assertThat(RagService.deepModelFor(RagTestFixtures.props(24000), QuestionIntent.Type.WHY))
                .as("empty by default: the configured model, exactly as before").isNull();
    }
}
