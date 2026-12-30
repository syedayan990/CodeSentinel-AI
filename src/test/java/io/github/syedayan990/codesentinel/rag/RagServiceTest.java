package io.github.syedayan990.codesentinel.rag;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.common.GlobalExceptionHandler;
import io.github.syedayan990.codesentinel.rag.api.ChatAnswer;
import io.github.syedayan990.codesentinel.rag.api.UsageInfo;
import io.github.syedayan990.codesentinel.repos.Repo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;

import java.util.ArrayList;
import java.util.List;

import static org.mockito.Mockito.lenient;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.SHA;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.chunk;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.props;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.repo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * RagService with every external dependency mocked. No OpenAI, PostgreSQL,
 * Redis or GitHub call is made. PromptBuilder and CitationExtractor are the
 * real (pure) implementations.
 */
@ExtendWith(MockitoExtension.class)
class RagServiceTest {

    private static final long USER = 7L;
    private static final long REPO = 10L;
    private static final String QUESTION_MARKER = "Q-MARKER-7f3a How are refunds processed?";
    private static final String FAKE_SECRET = "sk-test-FAKE-NOT-A-REAL-KEY-000000";

    @Mock private PermissionFilter permissionFilter;
    @Mock private EmbeddingModel embeddingModel;
    @Mock private HybridRetriever retriever;
    @Mock private ChatClient.Builder chatClientBuilder;
    @Mock private ChatClient chatClient;
    @Mock private ChatClient.ChatClientRequestSpec requestSpec;
    @Mock private ChatClient.CallResponseSpec callSpec;

    private RagService service;
    private Repo repo;
    private float[] vector;
    private ListAppender<ILoggingEvent> logs;
    private Logger ragLogger;

    @BeforeEach
    void setUp() {
        when(chatClientBuilder.build()).thenReturn(chatClient);
        service = new RagService(permissionFilter, embeddingModel, retriever,
                new PromptBuilder(props(24000)), new CitationExtractor(),
                new GroundingVerifier(new CitationExtractor()), props(24000), chatClientBuilder);

        repo = repo(REPO, USER, "octo/shop", SHA);
        vector = new float[1536];

        ragLogger = (Logger) LoggerFactory.getLogger(RagService.class);
        logs = new ListAppender<>();
        logs.start();
        ragLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        ragLogger.detachAppender(logs);
    }

    // ---- helpers -------------------------------------------------------------

    private void permitted() {
        when(permissionFilter.requireIndexedRepo(USER, REPO)).thenReturn(repo);
    }

    private void embeds() {
        when(embeddingModel.embedForResponse(List.of(QUESTION_MARKER)))
                .thenReturn(new EmbeddingResponse(List.of(new Embedding(vector, 0))));
    }

    private void retrieves(RetrievalResult rr) {
        when(retriever.retrieve(USER, REPO, QUESTION_MARKER, vector)).thenReturn(rr);
    }

    private static RetrievalResult twoChunks(int keywordHits, Double bestDistance) {
        return new RetrievalResult(List.of(
                new ScoredChunk(chunk(101, "src/Refund.java", "Refund.apply", "void apply() {}"), 0.03, 0.2, 1.0),
                new ScoredChunk(chunk(202, "src/My Order.java", null, "class Order {}"), 0.02, 0.3, null)),
                2, keywordHits, bestDistance);
    }

    private void llmReturns(ChatResponse response) {
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        lenient().when(requestSpec.options(any())).thenReturn(requestSpec);   // Per-request options
        when(requestSpec.call()).thenReturn(callSpec);
        when(callSpec.chatResponse()).thenReturn(response);
    }

    private static ChatResponse response(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))),
                ChatResponseMetadata.builder().model("gpt-test").usage(new DefaultUsage(100, 20, 120)).build());
    }

    private List<String> allLogText() {
        List<String> out = new ArrayList<>();
        for (ILoggingEvent e : logs.list) {
            out.add(e.getFormattedMessage());
            for (IThrowableProxy t = e.getThrowableProxy(); t != null; t = t.getCause()) {
                out.add(t.getMessage());
            }
        }
        return out;
    }

    private static void assertLlmUnavailable(ApiException e) {
        assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(e.getCode()).isEqualTo("LLM_UNAVAILABLE");
        ProblemDetail pd = new GlobalExceptionHandler().handleApiException(e);
        assertThat(pd.getStatus()).isEqualTo(502);
        assertThat(pd.getDetail()).isEqualTo("The AI model is temporarily unavailable. Please try again.");
        assertThat(String.valueOf(pd.getDetail()) + pd.getTitle() + pd.getProperties())
                .doesNotContain(FAKE_SECRET).doesNotContain("sk-").doesNotContain("Bearer");
    }

    // ---- success path ----------------------------------------------------------

    @Test
    void successfulAnswerWithCitationsUsageAndUngrounded() {
        permitted();
        embeds();
        retrieves(twoChunks(1, 0.2));
        llmReturns(response("Refunds go through Refund.apply [1]. Orders are in [2, 9]. Made up [7]."));

        ChatAnswer a = service.ask(USER, REPO, QUESTION_MARKER);

        assertThat(a.found()).isTrue();
        assertThat(a.llmCalled()).isTrue();
        assertThat(a.grounded()).isFalse();
        assertThat(a.answer()).isEqualTo("Refunds go through Refund.apply [1]. Orders are in [2]. Made up .");
        assertThat(a.citations()).extracting("id").containsExactly(1, 2);
        assertThat(a.citations().get(0).url())
                .isEqualTo("https://github.com/octo/shop/blob/" + SHA + "/src/Refund.java#L10-L20");
        assertThat(a.citations().get(0).symbol()).isEqualTo("Refund.apply");
        assertThat(a.citations().get(1).url()).contains("/src/My%20Order.java#L10-L20");
        assertThat(a.model()).isEqualTo("gpt-test");
        assertThat(a.usage()).isEqualTo(new UsageInfo(100, 20, 120));
        assertThat(a.retrieval().excerptsSent()).isEqualTo(2);
        assertThat(a.retrieval().vectorHits()).isEqualTo(2);
        assertThat(a.retrieval().keywordHits()).isEqualTo(1);
    }

    @Test
    void citationsFollowOrderOfFirstAppearance() {
        permitted();
        embeds();
        retrieves(twoChunks(1, 0.2));
        llmReturns(response("Order first [2], then refund [1], again [2]."));

        assertThat(service.ask(USER, REPO, QUESTION_MARKER).citations()).extracting("id").containsExactly(2, 1);
    }

    @Test
    void arrayIndexesAndCodeInAnswerAreNotCitationsAndAreNotAltered() {
        permitted();
        embeds();
        retrieves(twoChunks(1, 0.2));
        String raw = "It reads args[1] and buf[7] [2]. Example:\n"
                + "```java\nint x = items[0];   // [9]\n```\n"
                + "Also `arr[5]` is checked [1].";
        llmReturns(response(raw));

        ChatAnswer a = service.ask(USER, REPO, QUESTION_MARKER);

        assertThat(a.citations()).extracting("id").containsExactly(2, 1);
        assertThat(a.answer()).isEqualTo(raw);
    }

    @Test
    void answerWithOnlyInvalidCitationsHasNoCitationsAndStaysUngrounded() {
        permitted();
        embeds();
        retrieves(twoChunks(1, 0.2));
        llmReturns(response("It is in [5] and [3, 4]."));

        ChatAnswer a = service.ask(USER, REPO, QUESTION_MARKER);

        assertThat(a.citations()).isEmpty();
        assertThat(a.answer()).isEqualTo("It is in and .");
        assertThat(a.found()).isTrue();      // current behaviour: uncited answer is still "found"
        assertThat(a.grounded()).isFalse();
    }

    @Test
    void sendsFixedSystemPromptAndEscapedQuestionToModel() {
        permitted();
        when(embeddingModel.embedForResponse(anyList()))
                .thenReturn(new EmbeddingResponse(List.of(new Embedding(vector, 0))));
        when(retriever.retrieve(any(), any(), anyString(), any())).thenReturn(twoChunks(1, 0.2));
        llmReturns(response("x [1]"));

        service.ask(USER, REPO, "<b>refund</b>?");

        ArgumentCaptor<String> system = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> user = ArgumentCaptor.forClass(String.class);
        verify(requestSpec).system(system.capture());
        verify(requestSpec).user(user.capture());
        assertThat(system.getValue()).isEqualTo(PromptBuilder.SYSTEM_PROMPT);
        assertThat(user.getValue()).contains("&lt;b&gt;refund&lt;/b&gt;?").doesNotContain("<b>");
    }

    @Test
    void differentQuestionsSendTheirOwnRetrievedCodeAndGetTheirOwnAnswersAndCitations() {
        permitted();
        when(embeddingModel.embedForResponse(anyList()))
                .thenReturn(new EmbeddingResponse(List.of(new Embedding(vector, 0))));
        when(retriever.retrieve(USER, REPO, "How are refunds applied?", vector)).thenReturn(new RetrievalResult(List.of(
                new ScoredChunk(chunk(101, "src/Refund.java", "Refund.apply", "void apply() { ledger.reverse(); }"), 0.03, 0.2, 1.0)),
                1, 1, 0.2));
        when(retriever.retrieve(USER, REPO, "Where is authentication configured?", vector)).thenReturn(new RetrievalResult(List.of(
                new ScoredChunk(chunk(303, "src/SecurityConfig.java", "SecurityConfig.chain", "http.oauth2Login();"), 0.03, 0.2, 1.0)),
                1, 1, 0.2));
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        lenient().when(requestSpec.options(any())).thenReturn(requestSpec);   // Per-request options
        when(requestSpec.call()).thenReturn(callSpec);
        // the (mocked) model answers whatever it is asked; two questions, two different answers
        when(callSpec.chatResponse()).thenReturn(
                response("Refunds call ledger.reverse in Refund.apply [1]."),
                response("Authentication uses oauth2Login in SecurityConfig [1]."));

        ChatAnswer refunds = service.ask(USER, REPO, "How are refunds applied?");
        ChatAnswer auth = service.ask(USER, REPO, "Where is authentication configured?");

        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(requestSpec, org.mockito.Mockito.times(2)).user(prompts.capture());
        assertThat(prompts.getAllValues().get(0)).contains("ledger.reverse()").contains("src/Refund.java")
                .doesNotContain("oauth2Login");
        assertThat(prompts.getAllValues().get(1)).contains("http.oauth2Login();").contains("src/SecurityConfig.java")
                .doesNotContain("ledger.reverse");

        assertThat(refunds.answer()).isNotEqualTo(auth.answer());
        assertThat(refunds.citations()).singleElement().satisfies(c -> {
            assertThat(c.filePath()).isEqualTo("src/Refund.java");
            assertThat(c.startLine()).isEqualTo(10);
            assertThat(c.endLine()).isEqualTo(20);
        });
        assertThat(auth.citations()).singleElement().satisfies(c -> {
            assertThat(c.filePath()).isEqualTo("src/SecurityConfig.java");
            assertThat(c.url()).endsWith("/src/SecurityConfig.java#L10-L20");
        });
    }

    // ---- not found -------------------------------------------------------------

    @Test
    void modelNotFoundTokenYieldsNotFoundWithEmptyCitations() {
        permitted();
        embeds();
        retrieves(twoChunks(1, 0.2));
        llmReturns(response("  NOT_FOUND_IN_REPO \n"));

        ChatAnswer a = service.ask(USER, REPO, QUESTION_MARKER);

        assertThat(a.found()).isFalse();
        assertThat(a.llmCalled()).isTrue();
        assertThat(a.citations()).isEmpty();
        assertThat(a.grounded()).isFalse();
        assertThat(a.answer()).isEqualTo(ChatAnswer.NOT_FOUND_MESSAGE);
    }

    @Test
    void emptyRetrievalShortCircuitsBeforeTheModel() {
        permitted();
        embeds();
        retrieves(new RetrievalResult(List.of(), 0, 0, null));

        ChatAnswer a = service.ask(USER, REPO, QUESTION_MARKER);

        assertThat(a.found()).isFalse();
        assertThat(a.llmCalled()).isFalse();
        assertThat(a.citations()).isEmpty();
        assertThat(a.model()).isNull();
        assertThat(a.usage()).isNull();
        assertThat(a.answer()).isEqualTo(ChatAnswer.NOT_FOUND_MESSAGE);
        verifyNoInteractions(chatClient);
    }

    @Test
    void distanceGateSkipsModelWhenNoKeywordHitsAndVectorsTooFar() {
        permitted();
        embeds();
        retrieves(twoChunks(0, 0.61));   // maxDistance = 0.6

        ChatAnswer a = service.ask(USER, REPO, QUESTION_MARKER);

        assertThat(a.llmCalled()).isFalse();
        assertThat(a.found()).isFalse();
        assertThat(a.retrieval().excerptsSent()).isZero();
        assertThat(a.retrieval().bestDistance()).isEqualTo(0.61);
        verifyNoInteractions(chatClient);
    }

    /** Repository-scoped counts for the gate's R3/R4 (fixed numbers instead of SQL). */
    private static NotFoundGate.EvidenceSource evidence(int total, int literalFreq, int wordFreq, int coverage) {
        return new NotFoundGate.EvidenceSource() {
            @Override public int totalChunks() { return total; }
            @Override public int literalFrequency(QueryTerms.Literal l) { return literalFreq; }
            @Override public int wordFrequency(QueryTerms.ContentWord w) { return wordFreq; }
            @Override public int bestChunkCoverage(List<QueryTerms.ContentWord> words) { return coverage; }
        };
    }

    // Replaces distanceGateDoesNotFireWhenKeywordHitsExist, which pinned the old rule that any
    // keyword hit (an OR-of-prefix query matching e.g. "service:*") bypassed the distance gate.
    @Test
    void keywordHitsWithoutStrongEvidenceDoNotBypassTheGate() {
        permitted();
        embeds();
        retrieves(twoChunks(20, 0.95));          // many keyword hits, vectors too far
        when(retriever.evidenceSource(USER, REPO)).thenReturn(evidence(1000, 0, 0, 0));

        ChatAnswer a = service.ask(USER, REPO, QUESTION_MARKER);

        assertThat(a.llmCalled()).isFalse();
        assertThat(a.found()).isFalse();
        assertThat(a.answer()).isEqualTo(ChatAnswer.NOT_FOUND_MESSAGE);
        verify(retriever).evidenceSource(USER, REPO);   // looked up although keyword hits exist
        verifyNoInteractions(chatClient);
        assertThat(allLogText()).anyMatch(s -> s.contains("gate=NO_STRONG_EVIDENCE"))
                .noneMatch(s -> s.contains(QUESTION_MARKER));
    }

    @Test
    void rareLiteralInTheQuestionReachesTheModelWhenVectorsAreFar() {
        permitted();
        embeds();
        retrieves(twoChunks(0, 0.95));
        // QUESTION_MARKER contains the literal "Q-MARKER-7f3a": 3 of 1000 chunks contain all its parts.
        when(retriever.evidenceSource(USER, REPO)).thenReturn(evidence(1000, 3, 0, 0));
        llmReturns(response("answer [1]"));

        ChatAnswer a = service.ask(USER, REPO, QUESTION_MARKER);

        assertThat(a.llmCalled()).isTrue();
        assertThat(allLogText()).anyMatch(s -> s.contains("gate=LITERAL"));
    }

    @Test
    void contentWordCoverageReachesTheModelWhenVectorsAreFar() {
        String question = "How are refunds reconciled against ledger entries?";
        permitted();
        when(embeddingModel.embedForResponse(List.of(question)))
                .thenReturn(new EmbeddingResponse(List.of(new Embedding(vector, 0))));
        when(retriever.retrieve(USER, REPO, question, vector)).thenReturn(twoChunks(0, 0.95));
        // 4 content words, each in 5 of 1000 chunks; 3 of them occur together in one chunk.
        when(retriever.evidenceSource(USER, REPO)).thenReturn(evidence(1000, 0, 5, 3));
        llmReturns(response("answer [1]"));

        ChatAnswer a = service.ask(USER, REPO, question);

        assertThat(a.llmCalled()).isTrue();
        assertThat(allLogText()).anyMatch(s -> s.contains("gate=COVERAGE"));
    }

    @Test
    void identifierAndVectorEvidenceDecideWithoutTheEvidenceLookup() {
        permitted();
        embeds();
        retrieves(new RetrievalResult(twoChunks(0, 0.95).chunks(), 2, 0, 0.95, 1));   // identifier hit
        llmReturns(response("answer [1]"));
        assertThat(service.ask(USER, REPO, QUESTION_MARKER).llmCalled()).isTrue();

        retrieves(twoChunks(0, 0.5));                                                  // vector within distance
        assertThat(service.ask(USER, REPO, QUESTION_MARKER).llmCalled()).isTrue();

        verify(retriever, org.mockito.Mockito.never()).evidenceSource(any(), any());
        assertThat(allLogText()).anyMatch(s -> s.contains("gate=IDENTIFIER"))
                .anyMatch(s -> s.contains("gate=VECTOR"));
    }

    @Test
    void distanceGateIsStrictlyGreaterThanMaxDistance() {
        permitted();
        embeds();
        retrieves(twoChunks(0, 0.6));
        llmReturns(response("answer [1]"));

        assertThat(service.ask(USER, REPO, QUESTION_MARKER).llmCalled()).isTrue();
    }

    // ---- ordering / ownership --------------------------------------------------

    @Test
    void ownershipFailureStopsBeforeAnyEmbeddingRetrievalOrModelCall() {
        when(permissionFilter.requireIndexedRepo(USER, REPO)).thenThrow(
                new ApiException(HttpStatus.NOT_FOUND, "REPO_NOT_FOUND", "Repository not found."));

        assertThatThrownBy(() -> service.ask(USER, REPO, QUESTION_MARKER))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("REPO_NOT_FOUND");

        verifyNoInteractions(embeddingModel, retriever, chatClient);
    }

    @Test
    void unindexedRepoStopsBeforeAnyEmbeddingRetrievalOrModelCall() {
        when(permissionFilter.requireIndexedRepo(USER, REPO)).thenThrow(
                new ApiException(HttpStatus.CONFLICT, "REPO_NOT_INDEXED", "not indexed"));

        assertThatThrownBy(() -> service.ask(USER, REPO, QUESTION_MARKER))
                .extracting("code").isEqualTo("REPO_NOT_INDEXED");

        verifyNoInteractions(embeddingModel, retriever, chatClient);
    }

    @Test
    void callOrderIsPermissionThenEmbeddingThenRetrievalThenModel() {
        permitted();
        embeds();
        retrieves(twoChunks(1, 0.2));
        llmReturns(response("x [1]"));

        service.ask(USER, REPO, QUESTION_MARKER);

        InOrder order = inOrder(permissionFilter, embeddingModel, retriever, chatClient);
        order.verify(permissionFilter).requireIndexedRepo(USER, REPO);
        order.verify(embeddingModel).embedForResponse(List.of(QUESTION_MARKER));
        order.verify(retriever).retrieve(USER, REPO, QUESTION_MARKER, vector);
        order.verify(chatClient).prompt();
    }

    // ---- embedding failures ----------------------------------------------------

    @Test
    void emptyEmbeddingResultsGive502WithoutRetrieval() {
        permitted();
        when(embeddingModel.embedForResponse(anyList())).thenReturn(new EmbeddingResponse(List.of()));

        assertLlmUnavailable(catchThrowableOfType(ApiException.class,
                () -> service.ask(USER, REPO, QUESTION_MARKER)));
        verifyNoInteractions(retriever, chatClient);
    }

    @Test
    void nullEmbeddingResponseOrOutputGive502() {
        permitted();
        Embedding nullOutput = mock(Embedding.class);
        when(nullOutput.getOutput()).thenReturn(null);
        when(embeddingModel.embedForResponse(anyList()))
                .thenReturn(null)
                .thenReturn(new EmbeddingResponse(List.of(nullOutput)));

        assertLlmUnavailable(catchThrowableOfType(ApiException.class, () -> service.ask(USER, REPO, QUESTION_MARKER)));
        assertLlmUnavailable(catchThrowableOfType(ApiException.class, () -> service.ask(USER, REPO, QUESTION_MARKER)));
        verifyNoInteractions(retriever, chatClient);
    }

    @Test
    void embeddingProviderExceptionIsMappedTo502WithoutLeakingItsMessage() {
        permitted();
        when(embeddingModel.embedForResponse(anyList())).thenThrow(
                new RuntimeException("401 Incorrect API key provided: " + FAKE_SECRET));

        ApiException e = catchThrowableOfType(ApiException.class, () -> service.ask(USER, REPO, QUESTION_MARKER));

        assertLlmUnavailable(e);
        assertThat(e.getMessage()).doesNotContain(FAKE_SECRET);
        assertThat(e.getCause()).isNull();      // provider exception is not chained into the API error
        verifyNoInteractions(retriever, chatClient);
    }

    // ---- chat model failures ---------------------------------------------------

    @Test
    void chatModelExceptionIsMappedTo502WithoutLeakingItsMessage() {
        permitted();
        embeds();
        retrieves(twoChunks(1, 0.2));
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        lenient().when(requestSpec.options(any())).thenReturn(requestSpec);   // Per-request options
        when(requestSpec.call()).thenThrow(new RuntimeException("upstream 500, Authorization: Bearer " + FAKE_SECRET));

        ApiException e = catchThrowableOfType(ApiException.class, () -> service.ask(USER, REPO, QUESTION_MARKER));

        assertLlmUnavailable(e);
        assertThat(e.getCause()).isNull();
    }

    @Test
    void nullOrEmptyChatResponseGives502LlmEmptyResponse() {
        permitted();
        embeds();
        retrieves(twoChunks(1, 0.2));
        llmReturns(null);

        ApiException e = catchThrowableOfType(ApiException.class, () -> service.ask(USER, REPO, QUESTION_MARKER));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(e.getCode()).isEqualTo("LLM_EMPTY_RESPONSE");

        when(callSpec.chatResponse()).thenReturn(new ChatResponse(List.of()));
        ApiException e2 = catchThrowableOfType(ApiException.class, () -> service.ask(USER, REPO, QUESTION_MARKER));
        assertThat(e2.getCode()).isEqualTo("LLM_EMPTY_RESPONSE");
    }

    @Test
    void retrieverValidationErrorIsNotMappedTo502_currentBehaviour() {
        // E.g. a misconfigured embedding model returning 3072 dims. This surfaces as a
        // raw IllegalArgumentException -> GlobalExceptionHandler generic 500.
        permitted();
        embeds();
        when(retriever.retrieve(USER, REPO, QUESTION_MARKER, vector))
                .thenThrow(new IllegalArgumentException("Question embedding must contain exactly 1536 dimensions."));

        assertThatThrownBy(() -> service.ask(USER, REPO, QUESTION_MARKER))
                .isInstanceOf(IllegalArgumentException.class)
                .isNotInstanceOf(ApiException.class);
    }

    // ---- logging ---------------------------------------------------------------

    @Test
    void questionTextIsNeverLoggedOnSuccessNotFoundOrFailurePaths() {
        permitted();
        embeds();
        retrieves(twoChunks(1, 0.2));
        llmReturns(response("x [1]"));
        service.ask(USER, REPO, QUESTION_MARKER);

        retrieves(new RetrievalResult(List.of(), 0, 0, null));
        service.ask(USER, REPO, QUESTION_MARKER);

        retrieves(twoChunks(1, 0.2));
        when(requestSpec.call()).thenThrow(new RuntimeException("model down"));
        catchThrowableOfType(ApiException.class, () -> service.ask(USER, REPO, QUESTION_MARKER));

        doThrow(new RuntimeException("embed down")).when(embeddingModel).embedForResponse(anyList());
        catchThrowableOfType(ApiException.class, () -> service.ask(USER, REPO, QUESTION_MARKER));

        assertThat(logs.list).isNotEmpty();
        assertThat(allLogText()).noneMatch(s -> s != null && s.contains("Q-MARKER-7f3a"));
        assertThat(allLogText()).noneMatch(s -> s != null && s.contains("refunds processed"));
        // Length is logged instead of content.
        assertThat(logs.list.get(0).getFormattedMessage())
                .contains("questionChars=" + QUESTION_MARKER.length());
    }

    @Test
    void outcomeLogDoesNotContainAnswerTextOrRetrievedCode() {
        permitted();
        embeds();
        retrieves(twoChunks(1, 0.2));
        llmReturns(response("SECRET-ANSWER-BODY [1]"));

        service.ask(USER, REPO, QUESTION_MARKER);

        assertThat(allLogText()).noneMatch(s -> s != null
                && (s.contains("SECRET-ANSWER-BODY") || s.contains("void apply()") || s.contains("src/Refund.java")));
    }

    // ---- Phase 1: grounding is computed, not hard-coded ------------------------------

    @Test
    void supportedAnswerWithValidCitationsIsGrounded() {
        permitted();
        embeds();
        retrieves(twoChunks(1, 0.2));
        llmReturns(response("Refunds are handled by the `apply` method of Refund [1]. "
                + "The Order class is declared in its own file [2]."));

        ChatAnswer a = service.ask(USER, REPO, QUESTION_MARKER);

        assertThat(a.found()).isTrue();
        assertThat(a.grounded()).isTrue();
        assertThat(a.citations()).extracting("id").containsExactly(1, 2);
        assertThat(allLogText()).anyMatch(s -> s.contains("grounded=true grounding=GROUNDED"));
    }

    @Test
    void answerWithAnUncitedClaimIsNotGrounded() {
        permitted();
        embeds();
        retrieves(twoChunks(1, 0.2));
        llmReturns(response("Refunds are handled by the `apply` method [1]. "
                + "Every refund is also emailed to the customer immediately."));

        ChatAnswer a = service.ask(USER, REPO, QUESTION_MARKER);

        assertThat(a.found()).isTrue();
        assertThat(a.grounded()).isFalse();
        assertThat(allLogText()).anyMatch(s -> s.contains("grounding=UNCITED_CLAIM"));
    }

    @Test
    void answerWithAHallucinatedIdentifierIsNotGrounded() {
        permitted();
        embeds();
        retrieves(twoChunks(1, 0.2));
        llmReturns(response("Refunds are validated by `RefundValidator.check` first [1]."));

        assertThat(service.ask(USER, REPO, QUESTION_MARKER).grounded()).isFalse();
    }

    @Test
    void arrayIndexCodeInAnswerDoesNotCreateCitationsAndIsNotGroundedWithoutEvidence() {
        permitted();
        embeds();
        retrieves(twoChunks(1, 0.2));
        llmReturns(response("The handler reads args[1] and then items[2] from the request."));

        ChatAnswer a = service.ask(USER, REPO, QUESTION_MARKER);

        assertThat(a.citations()).isEmpty();
        assertThat(a.grounded()).isFalse();
        assertThat(a.answer()).contains("args[1]", "items[2]");
    }

    // ---- L3: robust NOT_FOUND_IN_REPO parsing ------------------------------------------

    @Test
    void notFoundTokenWithFormattingOrPunctuationIsStillNotFound() {
        for (String raw : List.of("**NOT_FOUND_IN_REPO**", "`NOT_FOUND_IN_REPO`", "NOT_FOUND_IN_REPO.",
                "\"NOT_FOUND_IN_REPO\"", "> NOT_FOUND_IN_REPO")) {
            assertThat(RagService.isNotFound(raw, false)).as(raw).isTrue();
        }
    }

    @Test
    void notFoundTokenInsideAnUncitedSentenceIsNotFoundButCitedAnswersAreKept() {
        assertThat(RagService.isNotFound("Sorry, NOT_FOUND_IN_REPO for this question.", false)).isTrue();
        assertThat(RagService.isNotFound("Refunds use apply [1]. NOT_FOUND_IN_REPO for emails.", true)).isFalse();
        assertThat(RagService.isNotFound("Refunds use apply [1].", true)).isFalse();
    }

    @Test
    void wrappedNotFoundTokenEndToEndGivesNotFoundAnswer() {
        permitted();
        embeds();
        retrieves(twoChunks(1, 0.2));
        llmReturns(response("**NOT_FOUND_IN_REPO**"));

        ChatAnswer a = service.ask(USER, REPO, QUESTION_MARKER);

        assertThat(a.found()).isFalse();
        assertThat(a.grounded()).isFalse();
        assertThat(a.citations()).isEmpty();
        assertThat(a.answer()).isEqualTo(ChatAnswer.NOT_FOUND_MESSAGE);
    }

    // ---- Phase 2: identifier hits bypass the distance gate -------------------------------

    @Test
    void exactIdentifierHitReachesTheModelEvenWhenVectorsAreFar() {
        permitted();
        embeds();
        RetrievalResult far = new RetrievalResult(
                twoChunks(0, 0.95).chunks(), 2, 0, 0.95, 1);   // no keyword hits, distance > 0.6
        retrieves(far);
        llmReturns(response("Refunds use `apply` [1]."));

        ChatAnswer a = service.ask(USER, REPO, QUESTION_MARKER);

        assertThat(a.llmCalled()).isTrue();
        assertThat(allLogText()).anyMatch(s -> s.contains("identifierHits=1"));
    }

    // ---- L5: provider exceptions are logged by type only ---------------------------------

    @Test
    void providerExceptionMessagesAndStackTracesNeverReachTheLogs() {
        permitted();
        when(embeddingModel.embedForResponse(List.of(QUESTION_MARKER)))
                .thenThrow(new RuntimeException("401 Incorrect API key provided: " + FAKE_SECRET,
                        new IllegalStateException("nested " + FAKE_SECRET)));

        catchThrowableOfType(ApiException.class, () -> service.ask(USER, REPO, QUESTION_MARKER));

        assertThat(allLogText()).noneMatch(s -> s != null && s.contains(FAKE_SECRET));
        assertThat(logs.list).allMatch(e -> e.getThrowableProxy() == null);
        assertThat(allLogText()).anyMatch(s -> s.contains("errorType=RuntimeException<-IllegalStateException"));
    }
}
