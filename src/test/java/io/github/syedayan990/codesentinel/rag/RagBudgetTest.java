package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.budget.BudgetAdvisor;
import io.github.syedayan990.codesentinel.budget.BudgetUnavailableException;
import io.github.syedayan990.codesentinel.budget.DailyBudgetExceededException;
import io.github.syedayan990.codesentinel.budget.RecordingLedger;
import io.github.syedayan990.codesentinel.budget.TokenEstimates;
import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.rag.api.RagStreamEvent;
import io.github.syedayan990.codesentinel.repos.Repo;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;
import reactor.core.publisher.Flux;
import reactor.test.scheduler.VirtualTimeScheduler;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

import static org.mockito.Mockito.lenient;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.SHA;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.chunk;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.props;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.repo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The RAG chat and stream under the daily budget. The question embedding reserves in RagService;
 * the completion reserves in BudgetAdvisor (exercised in BudgetAdvisorTest), which RagService feeds the owner.
 * Mocked embedding and chat client; no OpenAI, PostgreSQL or Redis call.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RagBudgetTest {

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

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        when(chatClientBuilder.build()).thenReturn(chatClient);
        Repo repo = repo(REPO, USER, "octo/shop", SHA);
        when(permissionFilter.requireIndexedRepo(USER, REPO)).thenReturn(repo);
        when(embeddingModel.embedForResponse(List.of(QUESTION))).thenReturn(new EmbeddingResponse(
                List.of(new Embedding(new float[1536], 0)),
                new EmbeddingResponseMetadata("text-embedding-3-small", new DefaultUsage(12, 0))));
        when(retriever.retrieve(eq(USER), eq(REPO), eq(QUESTION), any())).thenReturn(new RetrievalResult(List.of(
                new ScoredChunk(chunk(101, "src/Refund.java", "Refund.apply",
                        "void apply() { refundService.process(order); }"), 0.03, 0.2, 1.0)), 1, 1, 0.2));
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        lenient().when(requestSpec.options(any())).thenReturn(requestSpec);   // Per-request options
        when(requestSpec.advisors(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callSpec);
        when(requestSpec.stream()).thenReturn(streamSpec);
        when(callSpec.chatResponse()).thenReturn(new ChatResponse(List.of(new Generation(
                new AssistantMessage("Refunds go through refundService.process [1].")))));
        time = VirtualTimeScheduler.create();
    }

    @AfterEach
    void tearDown() {
        time.dispose();
    }

    private RagService rag(RecordingLedger ledger) {
        return new RagService(permissionFilter, embeddingModel, retriever, new PromptBuilder(props(24000)),
                new CitationExtractor(), new GroundingVerifier(new CitationExtractor()), props(24000), chatClientBuilder,
                ledger);
    }

    @Test
    @SuppressWarnings("unchecked")
    void theEmbeddingIsReservedAndTheChatAdvisorIsGivenTheOwner() {
        RecordingLedger ledger = new RecordingLedger(200_000);

        rag(ledger).ask(USER, REPO, QUESTION);

        assertThat(ledger.purposes).containsExactly("embedding");
        // Stage D: the embedding reserves the conservative byte upper bound and settles at the reported usage
        assertThat(ledger.reservations).singleElement().satisfies(r ->
                assertThat(r.tokens()).isEqualTo(TokenEstimates.embeddingUpperBound(QUESTION)));
        assertThat(ledger.settlements).singleElement().satisfies(s -> assertThat(s.charged()).isEqualTo(12));
        ArgumentCaptor<Consumer<ChatClient.AdvisorSpec>> params = ArgumentCaptor.forClass(Consumer.class);
        verify(requestSpec).advisors(params.capture());
        ChatClient.AdvisorSpec spec = mock(ChatClient.AdvisorSpec.class);
        params.getValue().accept(spec);
        verify(spec).param(BudgetAdvisor.USER_ID, USER);
    }

    @Test
    void anExhaustedDailyBudgetCallsNoModelAtAll() {
        RecordingLedger ledger = new RecordingLedger(10);              // smaller than the embedding reservation

        assertThatThrownBy(() -> rag(ledger).ask(USER, REPO, QUESTION))
                .isInstanceOfSatisfying(DailyBudgetExceededException.class, e -> {
                    assertThat(e.getStatus().value()).isEqualTo(429);
                    assertThat(e.getCode()).isEqualTo("DAILY_TOKEN_BUDGET_EXCEEDED");
                    assertThat(e.getRetryAfterSeconds()).isPositive();
                });
        verifyNoInteractions(embeddingModel, retriever);
        verify(chatClient, never()).prompt();
    }

    @Test
    void milestone1ABudgetRefusalFinishesTheDevelopmentTraceOnceWithItsCode() {
        java.util.List<io.github.syedayan990.codesentinel.rag.trace.RecordingRagTrace.TraceSnapshot> emitted =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        RagService traced = new RagService(permissionFilter, embeddingModel, retriever, new PromptBuilder(props(24000)),
                new CitationExtractor(), new GroundingVerifier(new CitationExtractor()), props(24000), chatClientBuilder,
                new RecordingLedger(10), io.github.syedayan990.codesentinel.optimize.RagOptimization.disabled(),
                io.github.syedayan990.codesentinel.observability.CodeSentinelMetrics.NOOP,
                io.github.syedayan990.codesentinel.rag.trace.RagTraceFactory.recordingTo(emitted::add));

        assertThatThrownBy(() -> traced.ask(USER, REPO, QUESTION)).isInstanceOf(DailyBudgetExceededException.class);

        assertThat(emitted).singleElement().satisfies(s -> {
            assertThat(s.failureCode()).isEqualTo("DAILY_TOKEN_BUDGET_EXCEEDED");
            assertThat(s.outcome()).isEqualTo(io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Outcome.FAILED);
            // Known measurement caveat (pre-existing order in RagService.embedQuestion): the trace hook runs before
            // the ledger reservation, so a ledger refusal shows ONE logical embedding call with MISSING usage even
            // though no provider request was sent. verifyNoInteractions below proves nothing was sent.
            assertThat(s.embeddingLogicalCalls()).isEqualTo(1);
            assertThat(s.embeddingUsage().status())
                    .isEqualTo(io.github.syedayan990.codesentinel.rag.trace.UsageStatus.MISSING);
            assertThat(s.chatLogicalCalls()).isZero();
        });
        verifyNoInteractions(embeddingModel, retriever);
    }

    @Test
    void anUnavailableBudgetStoreRefusesWithoutAnyModelCall() {
        RecordingLedger ledger = new RecordingLedger(200_000);
        ledger.unavailable = true;

        assertThatThrownBy(() -> rag(ledger).ask(USER, REPO, QUESTION))
                .isInstanceOfSatisfying(BudgetUnavailableException.class, e -> {
                    assertThat(e.getStatus().value()).isEqualTo(503);
                    assertThat(e.getMessage()).doesNotContain("Redis").doesNotContain("localhost");
                });
        verifyNoInteractions(embeddingModel);
        verify(chatClient, never()).prompt();
    }

    @Test
    void aBudgetRefusalInsideTheChatCallIsNotReportedAsAModelFailure() {
        RecordingLedger ledger = new RecordingLedger(200_000);
        when(callSpec.chatResponse()).thenThrow(new DailyBudgetExceededException(120));

        assertThatThrownBy(() -> rag(ledger).ask(USER, REPO, QUESTION))
                .isInstanceOfSatisfying(DailyBudgetExceededException.class,
                        e -> assertThat(e.getCode()).isEqualTo("DAILY_TOKEN_BUDGET_EXCEEDED"));

        doThrow(new BudgetUnavailableException()).when(callSpec).chatResponse();
        assertThatThrownBy(() -> rag(ledger).ask(USER, REPO, QUESTION))
                .isInstanceOf(BudgetUnavailableException.class);
    }

    @Test
    void aFailedEmbeddingIsSettledAtTheFullReservation() {
        RecordingLedger ledger = new RecordingLedger(200_000);
        when(embeddingModel.embedForResponse(List.of(QUESTION))).thenThrow(new RuntimeException("HTTP 500"));

        assertThatThrownBy(() -> rag(ledger).ask(USER, REPO, QUESTION))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("LLM_UNAVAILABLE"));
        assertThat(ledger.settlements).singleElement()
                .satisfies(s -> assertThat(s.charged()).isEqualTo(s.reservation().tokens()));
    }

    @Test
    void aStreamBudgetRefusalUsesTheStreamErrorEvent() {
        RecordingLedger ledger = new RecordingLedger(200_000);
        RagService rag = rag(ledger);
        RagStreamService streams = new RagStreamService(rag, new CitationExtractor(),
                new RagStreamProperties(Duration.ofSeconds(30), Duration.ofSeconds(120), Duration.ofSeconds(10)), time);

        when(streamSpec.chatResponse()).thenReturn(Flux.error(new DailyBudgetExceededException(3600)));
        RagStreamServiceTest.RecordingSink exhausted = new RagStreamServiceTest.RecordingSink();
        streams.start(rag.prepare(USER, REPO, QUESTION), exhausted);
        RagStreamEvent.Failure f = exhausted.failure();
        assertThat(f.code()).isEqualTo("DAILY_TOKEN_BUDGET_EXCEEDED");
        assertThat(f.message()).isEqualTo(DailyBudgetExceededException.MESSAGE);
        assertThat(exhausted.completions).isEqualTo(1);

        when(streamSpec.chatResponse()).thenReturn(Flux.error(new BudgetUnavailableException()));
        RagStreamServiceTest.RecordingSink down = new RagStreamServiceTest.RecordingSink();
        streams.start(rag.prepare(USER, REPO, QUESTION), down);
        assertThat(down.failure().code()).isEqualTo("TOKEN_BUDGET_UNAVAILABLE");
    }

    @Test
    @SuppressWarnings("unchecked")
    void withTheBudgetOffTheChatRequestIsBuiltExactlyAsBefore() {
        RagService plain = new RagService(permissionFilter, embeddingModel, retriever, new PromptBuilder(props(24000)),
                new CitationExtractor(), new GroundingVerifier(new CitationExtractor()), props(24000), chatClientBuilder);

        plain.ask(USER, REPO, QUESTION);

        verify(requestSpec, never()).advisors(any(Consumer.class));
    }
}
