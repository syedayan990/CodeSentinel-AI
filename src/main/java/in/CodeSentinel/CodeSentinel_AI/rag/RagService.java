
package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.budget.BudgetAdvisor;
import in.CodeSentinel.CodeSentinel_AI.budget.BudgetUnavailableException;
import in.CodeSentinel.CodeSentinel_AI.budget.DailyBudgetExceededException;
import in.CodeSentinel.CodeSentinel_AI.budget.DailyTokenLedger;
import in.CodeSentinel.CodeSentinel_AI.budget.TokenEstimates;
import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.Objects;
import in.CodeSentinel.CodeSentinel_AI.guard.InputGuard;
import in.CodeSentinel.CodeSentinel_AI.optimize.AnswerCache;
import in.CodeSentinel.CodeSentinel_AI.optimize.ModelRouter;
import in.CodeSentinel.CodeSentinel_AI.optimize.OptimizationProperties;
import in.CodeSentinel.CodeSentinel_AI.optimize.RagOptimization;
import in.CodeSentinel.CodeSentinel_AI.optimize.RouterAdvisor;
import in.CodeSentinel.CodeSentinel_AI.optimize.SymbolIndexTool;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import in.CodeSentinel.CodeSentinel_AI.rag.api.*;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.CandidateRef;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.PromptBounds;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.RagTrace;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.SpringAiUsage;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.TraceTypes.CallKind;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.TraceTypes.Outcome;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.TraceTypes.Stage;
import in.CodeSentinel.CodeSentinel_AI.repos.Repo;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.embedding.EmbeddingModel;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import reactor.core.publisher.Flux;

import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;

/**
 * The RAG pipeline shared by {@code POST /api/chat} and {@code POST /api/chat/stream}.
 *
 * <p>Both endpoints run the same three stages:
 * <ol>
 *   <li>{@link #prepare}: ownership check, question embedding, hybrid retrieval,
 *       not-found gate and prompt construction;</li>
 *   <li>generation: a blocking call ({@link #ask}) or a provider stream
 *       ({@link #streamGeneration});</li>
 *   <li>{@link #finalizeAnswer}: citation extraction, not-found detection,
 *       grounding verification and citation sanitization.</li>
 * </ol>
 */
@Service
public class RagService {

    private static final Logger log =
            LoggerFactory.getLogger(RagService.class);

    private final PermissionFilter permissionFilter;
    private final EmbeddingModel embeddingModel;
    private final HybridRetriever retriever;
    private final PromptBuilder promptBuilder;
    private final CitationExtractor citationExtractor;
    private final GroundingVerifier groundingVerifier;
    private final RagProperties props;
    private final ChatClient chatClient;
    /**
     * Part 10: the owner's shared daily budget. The question embedding reserves here directly; the chat
     * completion reserves in {@link BudgetAdvisor}, which needs the owner as an advisor parameter.
     */
    private final DailyTokenLedger ledger;
    /**
     * Part 10 cost / latency features (exact and semantic answer cache, symbol index, model routing, parallel
     * retrieval); every one OFF unless configured (see {@link OptimizationProperties}).
     */
    private final RagOptimization optimization;

    /** Without daily accounting (unit tests and the isolated eval context). */
    public RagService(
            PermissionFilter permissionFilter,
            EmbeddingModel embeddingModel,
            HybridRetriever retriever,
            PromptBuilder promptBuilder,
            CitationExtractor citationExtractor,
            GroundingVerifier groundingVerifier,
            RagProperties props,
            ChatClient.Builder chatClientBuilder
    ) {
        this(permissionFilter, embeddingModel, retriever, promptBuilder, citationExtractor, groundingVerifier, props,
                chatClientBuilder, DailyTokenLedger.DISABLED);
    }

    /** With daily accounting, without the Part 10 optimizations (every one off: the pre-Part-10 pipeline). */
    public RagService(
            PermissionFilter permissionFilter,
            EmbeddingModel embeddingModel,
            HybridRetriever retriever,
            PromptBuilder promptBuilder,
            CitationExtractor citationExtractor,
            GroundingVerifier groundingVerifier,
            RagProperties props,
            ChatClient.Builder chatClientBuilder,
            DailyTokenLedger ledger
    ) {
        this(permissionFilter, embeddingModel, retriever, promptBuilder, citationExtractor, groundingVerifier, props,
                chatClientBuilder, ledger, RagOptimization.disabled());
    }

    @Autowired
    public RagService(
            PermissionFilter permissionFilter,
            EmbeddingModel embeddingModel,
            HybridRetriever retriever,
            PromptBuilder promptBuilder,
            CitationExtractor citationExtractor,
            GroundingVerifier groundingVerifier,
            RagProperties props,
            ChatClient.Builder chatClientBuilder,
            DailyTokenLedger ledger,
            RagOptimization optimization
    ) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.optimization = optimization == null ? RagOptimization.disabled() : optimization;
        this.permissionFilter = permissionFilter;
        this.embeddingModel = embeddingModel;
        this.retriever = retriever;
        this.promptBuilder = promptBuilder;
        this.citationExtractor = citationExtractor;
        this.groundingVerifier = groundingVerifier;
        this.props = props;
        this.chatClient = chatClientBuilder.build();
    }

    public ChatAnswer ask(Long userId, Long repoId, String question) {
        return ask(userId, repoId, question, RagTrace.NOOP);
    }

    /**
     * {@link #ask(Long, Long, String)} with evaluation instrumentation. Production passes
     * {@link RagTrace#NOOP}; with NOOP no extra clock read, list or usage object is created.
     */
    ChatAnswer ask(Long userId, Long repoId, String question, RagTrace trace) {

        Prepared prepared = prepare(userId, repoId, question, trace);

        if (prepared.isShortCircuited()) {
            return prepared.notFoundAnswer();
        }

        final boolean tracing = trace.enabled();
        long modelStart = 0L;
        if (tracing) {
            // Before the paid call; a recording trace may veto it here (budget guard).
            trace.providerCallStarting(CallKind.CHAT,
                    PromptBounds.chatInputTokens(prepared.prompt().system(), prepared.prompt().user()));
            modelStart = System.nanoTime();
        }

        ChatResponse response;

        try {

            response = request(prepared)
                    .call()
                    .chatResponse();

        } catch (DailyBudgetExceededException | BudgetUnavailableException e) {

            // Part 10: a budget refusal (429) or fail-closed refusal (503) from BudgetAdvisor, not a model failure.
            // No provider request was made.
            if (tracing) {
                trace.stage(Stage.MODEL, System.nanoTime() - modelStart);
                traceFailure(trace, e.getCode(), Outcome.FAILED);
            }
            throw e;

        } catch (RuntimeException e) {

            // Exception types only: provider messages can echo keys or request details.
            log.error(
                    "LLM call failed for userId={} repoId={} errorType={}",
                    userId,
                    repoId,
                    errorTypes(e)
            );

            if (tracing) {
                trace.stage(Stage.MODEL, System.nanoTime() - modelStart);
                traceFailure(trace, "LLM_UNAVAILABLE", isTimeout(e) ? Outcome.TIMEOUT : Outcome.FAILED);
            }

            throw llmUnavailable();
        }

        if (tracing) {
            trace.stage(Stage.MODEL, System.nanoTime() - modelStart);
            ChatResponseMetadata m = response == null ? null : response.getMetadata();
            trace.chatUsage(SpringAiUsage.chat(m == null ? null : m.getUsage()));
            trace.responseModel(m == null ? null : m.getModel());
        }

        String rawText;
        try {
            rawText = extractText(response);
        } catch (ApiException e) {
            if (tracing) {
                traceFailure(trace, e.getCode(), Outcome.FAILED);
            }
            throw e;
        }

        // Extract model and token usage metadata.
        ChatResponseMetadata meta = response.getMetadata();

        Usage usage = meta == null ? null : meta.getUsage();

        UsageInfo usageInfo = usage == null
                ? null
                : new UsageInfo(
                usage.getPromptTokens(),
                usage.getCompletionTokens(),
                usage.getTotalTokens()
        );

        return finalizeAnswer(
                prepared,
                rawText,
                meta == null ? null : meta.getModel(),
                usageInfo
        );
    }

    /**
     * Shared pre-generation stage. The order is security relevant: the ownership /
     * indexed check runs before any paid embedding or model call, and retrieval is
     * scoped to the owner in SQL.
     *
     * <p>Rate limiting is not applied here; each controller acquires exactly once
     * per incoming request before calling this method.
     *
     * @throws ApiException 404/409 from {@link PermissionFilter}, 502 when embedding fails
     */
    public Prepared prepare(Long userId, Long repoId, String question) {
        return prepare(userId, repoId, question, RagTrace.NOOP);
    }

    /**
     * {@link #prepare(Long, Long, String)} with evaluation instrumentation. With
     * {@link RagTrace#NOOP} the only added work is one {@code enabled()} check.
     */
    Prepared prepare(Long userId, Long repoId, String question, RagTrace trace) {

        long startNanos = System.nanoTime();

        final boolean tracing = trace.enabled();
        long mark = startNanos;

        // Layer 0 (Part 9): refuse prompt-injection attempts in the question before any repository lookup,
        // embedding, retrieval or model call. One failure trace, no stage (nothing ran).
        try {
            InputGuard.checkQuestion(question);
        } catch (ApiException e) {
            if (tracing) {
                traceFailure(trace, e.getCode(), Outcome.FAILED);
            }
            throw e;
        }

        // Layer 1: Verify repository ownership and indexed state.
        Repo repo;
        try {
            repo = permissionFilter.requireIndexedRepo(userId, repoId);
        } catch (ApiException e) {
            if (tracing) {
                trace.stage(Stage.PERMISSION, System.nanoTime() - mark);
                traceFailure(trace, e.getCode(), Outcome.FAILED);
            }
            throw e;
        }
        if (tracing) {
            mark = stage(trace, Stage.PERMISSION, mark);
        }

        // Part 10 (each route off unless configured): answers that need no OpenAI call at all, AFTER the Part 9
        // input guard and the ownership check above. Exact-wording cache, then the symbol index for a pure
        // "where is X?" question. Neither reserves budget: no provider call is made.
        Optional<ChatAnswer> early = exactCacheOrSymbolIndex(userId, repo, question, startNanos);
        if (early.isPresent()) {
            return shortCircuit(userId, repoId, question, repo, early.get(), startNanos, trace);
        }

        // Part 10: keyword + identifier SQL on bounded background slots while the question is embedded.
        HybridRetriever.LexicalPrefetch lexical = optimization.parallelRetrievalOn()
                ? retriever.startLexical(optimization.parallel(), userId, repo.getId(), question)
                : null;

        // Generate the question embedding outside the retrieval transaction.
        float[] questionVector;
        try {
            questionVector = embedQuestion(userId, question, trace);
        } catch (ApiException e) {
            if (lexical != null) {
                lexical.cancel();
            }
            if (tracing) {
                trace.stage(Stage.EMBEDDING, System.nanoTime() - mark);
                traceFailure(trace, e.getCode(), Outcome.FAILED);
            }
            throw e;
        } catch (RuntimeException e) {
            if (lexical != null) {
                lexical.cancel();
            }
            throw e;
        }
        if (tracing) {
            mark = stage(trace, Stage.EMBEDDING, mark);
        }

        // Part 10: a cached answer to a question with the same guard and nearly the same meaning (the embedding
        // was paid and accounted; retrieval and the model are not).
        if (optimization.semanticCacheOn()) {
            Optional<AnswerCache.Hit> similar = optimization.cache().semantic(userId, repo, question, questionVector);
            if (similar.isPresent()) {
                if (lexical != null) {
                    lexical.cancel();
                }
                return shortCircuit(userId, repoId, question, repo, cached(similar.get(), startNanos), startNanos,
                        trace);
            }
        }

        // Layer 2: Repository and user isolation is enforced in SQL. With parallel retrieval the lexical results
        // are awaited BEFORE the read-only transaction starts (no connection is held while waiting).
        RetrievalResult rr = lexical == null
                ? retriever.retrieve(userId, repo.getId(), question, questionVector)
                : retriever.retrieveWithLexical(userId, repo.getId(), questionVector, retriever.awaitLexical(lexical));
        if (tracing) {
            mark = stage(trace, Stage.RETRIEVAL, mark);
            trace.rankedCandidates(refs(rr.chunks(), true));
        }

        // Pre-LLM not-found gate (shared with the retrieval benchmark; see NotFoundGate).
        // Identifier matches and vector distance decide first; only otherwise are
        // repository-scoped literal / coverage counts looked up. Raw keyword hit counts
        // are never evidence. maxDistance is provisional and must be calibrated using real evals.
        NotFoundGate.Decision gate = NotFoundGate.decide(
                rr,
                props.maxDistance(),
                QueryTerms.of(question),
                () -> retriever.evidenceSource(userId, repo.getId())
        );
        if (tracing) {
            mark = stage(trace, Stage.GATE, mark);
            trace.gateReason(gate.reason() == null ? null : gate.reason().name());
        }

        if (gate.notFound()) {

            ChatAnswer answer = new ChatAnswer(
                    ChatAnswer.NOT_FOUND_MESSAGE,
                    false,
                    false,
                    List.of(),
                    false,
                    null,
                    null,
                    new RetrievalStats(
                            rr.vectorHits(),
                            rr.keywordHits(),
                            0,
                            rr.bestDistance()
                    ),
                    elapsedMs(startNanos)
            );

            logOutcome(userId, repoId, question, answer, rr.identifierHits(), gate.reason(), null);

            if (tracing) {
                // No chat invocation happened: zero chat calls, NOT_APPLICABLE chat usage.
                trace.outcome(Outcome.NOT_CALLED);
                trace.finish();
            }

            return new Prepared(userId, repoId, question, repo, rr, null, answer, startNanos, gate.reason(), trace);
        }

        // Build the prompt using only retrieved repository excerpts.
        PromptBuilder.BuiltPrompt prompt =
                promptBuilder.build(question, rr.chunks());
        if (tracing) {
            stage(trace, Stage.PROMPT_BUILD, mark);
            trace.sentExcerpts(refs(prompt.included(), false));
        }

        // Part 10: cheap model for look-ups, the configured model otherwise (null = no change; routing off = null).
        ModelRouter.ModelChoice choice = optimization.router().chooseModel(question);
        if (choice.model() != null) {
            log.debug("RAG route userId={} repoId={} tier={} reason={}", userId, repoId, choice.tier(), choice.reason());
        }

        return new Prepared(userId, repoId, question, repo, rr, prompt, null, startNanos, gate.reason(), trace,
                questionVector, choice.model());
    }

    // ------------------------------------------------------------------ Part 10 routes without a model call

    /** Exact-wording cache, then the symbol index for a pure "where is X?" question. */
    private Optional<ChatAnswer> exactCacheOrSymbolIndex(Long userId, Repo repo, String question, long startNanos) {
        if (optimization.exactCacheOn()) {
            Optional<AnswerCache.Hit> hit = optimization.cache().exact(repo, question);
            if (hit.isPresent()) {
                return Optional.of(cached(hit.get(), startNanos));
            }
        }
        if (optimization.symbolIndexOn() && userId != null) {
            Optional<SymbolIndexTool.SymbolTarget> target = SymbolIndexTool.target(question);
            if (target.isPresent()) {
                Optional<SymbolIndexTool.Answer> located = optimization.symbols().answer(userId, repo, target.get());
                if (located.isPresent()) {
                    return Optional.of(new ChatAnswer(located.get().text(), true, true, located.get().citations(),
                            false, null, null, new RetrievalStats(0, 0, 0, null), elapsedMs(startNanos),
                            ChatAnswer.BY_SYMBOL_INDEX));
                }
            }
        }
        return Optional.empty();
    }

    /** A cache hit as the response DTO: no model call, no usage, no retrieval. */
    private static ChatAnswer cached(AnswerCache.Hit hit, long startNanos) {
        AnswerCache.CachedAnswer c = hit.answer();
        return new ChatAnswer(c.answer(), c.found(), c.grounded(), c.citations(), false, c.model(), null,
                new RetrievalStats(0, 0, 0, null), elapsedMs(startNanos), hit.answeredBy());
    }

    /** A final answer without generation: /api/chat returns it, /api/chat/stream sends it as the done event. */
    private static Prepared shortCircuit(Long userId, Long repoId, String question, Repo repo, ChatAnswer answer,
                                         long startNanos,
                                         RagTrace trace) {
        log.info("RAG userId={} repoId={} questionChars={} answeredBy={} llmCalled=false citations={} latencyMs={}",
                userId, repoId, question.length(), answer.answeredBy(), answer.citations().size(), answer.latencyMs());
        if (trace.enabled()) {
            trace.outcome(Outcome.NOT_CALLED);
            trace.finish();
        }
        return new Prepared(userId, repoId, question, repo, null, null, answer, startNanos, null, trace);
    }

    /** Records one stage and returns the new mark. Called only while tracing. */
    private static long stage(RagTrace trace, Stage stage, long mark) {
        long now = System.nanoTime();
        trace.stage(stage, now - mark);
        return now;
    }

    /** Path / line references in rank order; no text, no database ids. Called only while tracing. */
    private static List<CandidateRef> refs(List<ScoredChunk> chunks, boolean withScore) {
        List<CandidateRef> out = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            RetrievedChunk c = chunks.get(i).chunk();
            out.add(new CandidateRef(c.filePath(), c.startLine(), c.endLine(), c.symbolName(), i + 1,
                    withScore ? chunks.get(i).rrfScore() : null));
        }
        return out;
    }

    static void traceFailure(RagTrace trace, String safeCode, Outcome outcome) {
        trace.failure(safeCode);
        trace.outcome(outcome);
        trace.finish();
    }

    /** True when the cause chain shows a provider/client timeout (types only, no messages). */
    static boolean isTimeout(Throwable e) {
        int depth = 0;
        for (Throwable t = e; t != null && depth < 8; t = t.getCause(), depth++) {
            if (t instanceof InterruptedIOException || t instanceof TimeoutException) {
                return true;
            }
        }
        return false;
    }

    /**
     * Streaming generation for a prepared request, via the same ChatClient as
     * {@link #ask}. Nothing is sent to the provider until the Flux is subscribed.
     * Cancelling the subscription cancels the provider stream (Spring AI's
     * OpenAiChatModel closes the underlying HTTP stream when its sink is disposed).
     * Errors are passed through unchanged; callers must not expose their messages.
     */
    Flux<ChatResponse> streamGeneration(Prepared prepared) {

        if (prepared.isShortCircuited()) {
            return Flux.error(new IllegalStateException("Request was answered without generation."));
        }

        return Flux.defer(() -> {
            RagTrace trace = prepared.trace();
            if (trace.enabled()) {
                // At subscription, immediately before the provider request; may veto (budget guard).
                trace.providerCallStarting(CallKind.CHAT,
                        PromptBounds.chatInputTokens(prepared.prompt().system(), prepared.prompt().user()));
            }
            return request(prepared)
                    .stream()
                    .chatResponse();
        });
    }

    /**
     * The chat request for a prepared prompt. Part 10: with the budget enabled the owner is passed to
     * {@link BudgetAdvisor} (which refuses a request without one); with it disabled the request is built exactly
     * as before, without an {@code advisors(...)} call.
     */
    private ChatClient.ChatClientRequestSpec request(Prepared prepared) {
        ChatClient.ChatClientRequestSpec spec = chatClient.prompt()
                .system(prepared.prompt().system())
                .user(prepared.prompt().user());
        Map<String, Object> params = new HashMap<>();
        if (ledger.enabled() && prepared.userId() != null) {
            params.put(BudgetAdvisor.USER_ID, prepared.userId());
        }
        // Part 10: the routed model (RouterAdvisor), only when routing chose one
        if (prepared.routedModel() != null) {
            params.put(RouterAdvisor.MODEL, prepared.routedModel());
        }
        if (!params.isEmpty()) {
            spec = spec.advisors(a -> params.forEach(a::param));
        }
        return spec;
    }

    /**
     * Shared final-answer stage: citation extraction, not-found detection, grounding
     * verification, citation sanitization and the response DTO. Also logs the outcome.
     *
     * @param rawText the complete model output, trimmed (as {@link #extractText} does)
     * @param model   provider model name, or null
     * @param usage   provider-reported token usage, or null when unknown
     */
    ChatAnswer finalizeAnswer(Prepared prepared, String rawText, String model, UsageInfo usage) {

        if (prepared.isShortCircuited()) {
            throw new IllegalStateException("Request was answered without generation.");
        }

        Repo repo = prepared.repo();
        RetrievalResult rr = prepared.retrieval();
        List<ScoredChunk> included = prepared.prompt().included();

        // Extract only citation IDs belonging to supplied excerpts.
        List<Integer> validIds =
                citationExtractor.extract(rawText, included.size());

        boolean found = !isNotFound(rawText, !validIds.isEmpty());

        List<Citation> citations = List.of();
        String answerText = ChatAnswer.NOT_FOUND_MESSAGE;
        GroundingVerifier.Outcome grounding = null;

        if (found) {

            // Claim-level evidence check on the model's raw output
            // (before invalid citation markers are removed).
            grounding = groundingVerifier.verify(rawText, included);

            // Remove invalid citation references from the displayed answer.
            // Code blocks and subscripts such as arr[0] are left untouched.
            answerText = citationExtractor.sanitize(
                    rawText,
                    included.size()
            );

            citations = validIds.stream()
                    .map(n -> {

                        RetrievedChunk chunk =
                                included.get(n - 1).chunk();

                        return Citation.of(
                                n,
                                repo.getFullName(),
                                chunk.commitSha(),
                                chunk.filePath(),
                                chunk.startLine(),
                                chunk.endLine(),
                                chunk.symbolName()
                        );
                    })
                    .toList();
        }

        // Grounded only when every claim cites valid excerpts and every named
        // identifier / quoted code line exists in that evidence (see GroundingVerifier).
        boolean grounded = grounding == GroundingVerifier.Outcome.GROUNDED;

        ChatAnswer chatAnswer = new ChatAnswer(
                answerText,
                found,
                grounded,
                citations,
                true,
                model,
                usage,
                new RetrievalStats(
                        rr.vectorHits(),
                        rr.keywordHits(),
                        included.size(),
                        rr.bestDistance()
                ),
                elapsedMs(prepared.startNanos())
        );

        logOutcome(prepared.userId(), prepared.repoId(), prepared.question(),
                chatAnswer, rr.identifierHits(), prepared.gateReason(), grounding);

        RagTrace trace = prepared.trace();
        if (trace.enabled()) {
            trace.grounding(grounding == null ? null : grounding.name());
            trace.outcome(Outcome.COMPLETED);
            trace.finish();
        }

        // Part 10: later identical / similar questions about this commit may be answered from the cache. Only a
        // found, grounded, cited answer that passes the output guard is stored (AnswerCache.acceptable); the
        // cache never fails the request.
        if (optimization.exactCacheOn()) {
            optimization.cache().store(repo, prepared.question(), prepared.questionVector(), chatAnswer);
        }

        return chatAnswer;
    }

    /**
     * The model signals "not in this repository" with {@link PromptBuilder#NOT_FOUND_TOKEN}.
     * Tolerates surrounding whitespace, quotes, backticks, emphasis and trailing
     * punctuation; a token embedded in a longer answer counts only when the answer
     * has no valid citations (an uncited answer that also says "not found").
     */
    static boolean isNotFound(String rawText, boolean hasValidCitations) {

        if (rawText == null) {
            return true;
        }

        String core = rawText.strip()
                .replaceAll("^[\\s`*_\"'>]+", "")
                .replaceAll("[\\s`*_\"'.!:]+$", "");

        if (PromptBuilder.NOT_FOUND_TOKEN.equals(core)) {
            return true;
        }

        return rawText.contains(PromptBuilder.NOT_FOUND_TOKEN) && !hasValidCitations;
    }

    private float[] embedQuestion(Long userId, String question, RagTrace trace) {

        final boolean tracing = trace.enabled();
        if (tracing) {
            // Before the paid call (outside the try: a budget veto must not become LLM_UNAVAILABLE).
            trace.providerCallStarting(CallKind.EMBEDDING, PromptBounds.embeddingInputTokens(question));
        }

        // Part 10: the question embedding is billable user spend: reserve BEFORE the call (outside the try, so a
        // 429/503 budget refusal is not turned into LLM_UNAVAILABLE), settle at the reported usage afterwards.
        DailyTokenLedger.Reservation reservation = DailyTokenLedger.Reservation.NONE;
        long estimate = TokenEstimates.embeddingUpperBound(question);   // conservative: content tokens <= UTF-8 bytes
        if (ledger.enabled()) {
            if (userId == null || userId < 1) {
                throw new IllegalStateException("embedding has no budget owner");
            }
            reservation = ledger.reserve(userId, estimate, "embedding");
        }
        long charged = estimate;

        try {

            var embeddingResponse =
                    embeddingModel.embedForResponse(List.of(question));

            if (embeddingResponse != null && embeddingResponse.getMetadata() != null) {
                charged = TokenEstimates.embeddingTokens(embeddingResponse.getMetadata().getUsage(), estimate);
            }

            if (tracing && embeddingResponse != null) {
                var md = embeddingResponse.getMetadata();
                trace.embeddingUsage(SpringAiUsage.embedding(md == null ? null : md.getUsage()));
                trace.embeddingModel(md == null ? null : md.getModel());
            }

            if (embeddingResponse == null
                    || embeddingResponse.getResults() == null
                    || embeddingResponse.getResults().isEmpty()
                    || embeddingResponse.getResults().get(0).getOutput() == null) {

                throw new IllegalStateException(
                        "Embedding API returned an empty result."
                );
            }

            return embeddingResponse
                    .getResults()
                    .get(0)
                    .getOutput();

        } catch (RuntimeException e) {

            // Exception types only: provider messages can echo keys or request details.
            log.error("Question embedding failed errorType={}", errorTypes(e));

            throw llmUnavailable();

        } finally {
            // exactly once, whatever happened: reported usage, else the full reservation (pessimistic)
            ledger.settle(reservation, charged);
        }
    }

    private static String extractText(ChatResponse response) {

        if (response == null
                || response.getResult() == null
                || response.getResult().getOutput() == null
                || response.getResult().getOutput().getText() == null) {

            throw new ApiException(
                    HttpStatus.BAD_GATEWAY,
                    "LLM_EMPTY_RESPONSE",
                    "The AI model returned an empty response."
            );
        }

        return response.getResult()
                .getOutput()
                .getText()
                .trim();
    }

    static ApiException llmUnavailable() {
        return new ApiException(
                HttpStatus.BAD_GATEWAY,
                "LLM_UNAVAILABLE",
                "The AI model is temporarily unavailable. Please try again."
        );
    }

    /** Simple class names along the cause chain (no messages), e.g. "NonTransientAiException<-IOException". */
    static String errorTypes(Throwable e) {
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        for (Throwable t = e; t != null && depth < 4; t = t.getCause(), depth++) {
            if (depth > 0) {
                sb.append("<-");
            }
            sb.append(t.getClass().getSimpleName());
        }
        return sb.toString();
    }

    private static long elapsedMs(long startNanos) {

        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private static void logOutcome(
            Long userId,
            Long repoId,
            String question,
            ChatAnswer answer,
            int identifierHits,
            NotFoundGate.Reason gate,
            GroundingVerifier.Outcome grounding
    ) {

        log.info(
                "RAG userId={} repoId={} questionChars={} "
                        + "vectorHits={} keywordHits={} identifierHits={} excerpts={} "
                        + "bestDistance={} gate={} llmCalled={} found={} "
                        + "grounded={} grounding={} citations={} tokens={} latencyMs={}",

                userId,
                repoId,
                question.length(),
                answer.retrieval().vectorHits(),
                answer.retrieval().keywordHits(),
                identifierHits,
                answer.retrieval().excerptsSent(),
                answer.retrieval().bestDistance(),
                gate,
                answer.llmCalled(),
                answer.found(),
                answer.grounded(),
                grounding,
                answer.citations().size(),
                answer.usage() == null
                        ? null
                        : answer.usage().totalTokens(),
                answer.latencyMs()
        );
    }

    /**
     * Result of {@link #prepare}: either a final not-found answer (no model call
     * needed) or a built prompt ready for generation. The prompt, question and
     * retrieved code are package-private so the web layer cannot expose them.
     */
    public static final class Prepared {

        private final Long userId;
        private final Long repoId;
        private final String question;
        private final Repo repo;
        private final RetrievalResult retrieval;
        private final PromptBuilder.BuiltPrompt prompt;
        private final ChatAnswer notFoundAnswer;
        private final long startNanos;
        private final NotFoundGate.Reason gateReason;
        private final RagTrace trace;
        private final float[] questionVector;
        private final String routedModel;

        Prepared(
                Long userId,
                Long repoId,
                String question,
                Repo repo,
                RetrievalResult retrieval,
                PromptBuilder.BuiltPrompt prompt,
                ChatAnswer notFoundAnswer,
                long startNanos,
                NotFoundGate.Reason gateReason
        ) {
            this(userId, repoId, question, repo, retrieval, prompt, notFoundAnswer, startNanos, gateReason,
                    RagTrace.NOOP);
        }

        Prepared(
                Long userId,
                Long repoId,
                String question,
                Repo repo,
                RetrievalResult retrieval,
                PromptBuilder.BuiltPrompt prompt,
                ChatAnswer notFoundAnswer,
                long startNanos,
                NotFoundGate.Reason gateReason,
                RagTrace trace
        ) {
            this(userId, repoId, question, repo, retrieval, prompt, notFoundAnswer, startNanos, gateReason, trace,
                    null, null);
        }

        Prepared(
                Long userId,
                Long repoId,
                String question,
                Repo repo,
                RetrievalResult retrieval,
                PromptBuilder.BuiltPrompt prompt,
                ChatAnswer notFoundAnswer,
                long startNanos,
                NotFoundGate.Reason gateReason,
                RagTrace trace,
                float[] questionVector,
                String routedModel
        ) {
            this.questionVector = questionVector;
            this.routedModel = routedModel;
            this.trace = trace == null ? RagTrace.NOOP : trace;
            this.userId = userId;
            this.repoId = repoId;
            this.question = question;
            this.repo = repo;
            this.retrieval = retrieval;
            this.prompt = prompt;
            this.notFoundAnswer = notFoundAnswer;
            this.startNanos = startNanos;
            this.gateReason = gateReason;
        }

        /** Evaluation trace of this request; {@link RagTrace#NOOP} in production. Never exposed to the web layer. */
        RagTrace trace() {
            return trace;
        }

        /** Why the not-found gate let the question through or stopped it (logged; never sent to clients). */
        NotFoundGate.Reason gateReason() {
            return gateReason;
        }

        /**
         * True when the answer is final without generation: the not-found gate, or (Part 10) an answer-cache hit or
         * the symbol index ({@link ChatAnswer#answeredBy()} says which).
         */
        public boolean isShortCircuited() {
            return notFoundAnswer != null;
        }

        /** The final answer when short-circuited (not found, cache or symbol index), else null. */
        public ChatAnswer notFoundAnswer() {
            return notFoundAnswer;
        }

        /** Part 10: the question embedding (semantic cache store); null when short-circuited before embedding. */
        float[] questionVector() {
            return questionVector;
        }

        /** Part 10: the model {@link ModelRouter} chose, or null for the configured default. */
        String routedModel() {
            return routedModel;
        }

        /** Retrieval statistics (the same values {@code /api/chat} returns). */
        public RetrievalStats retrievalStats() {
            if (notFoundAnswer != null) {
                return notFoundAnswer.retrieval();
            }
            return new RetrievalStats(
                    retrieval.vectorHits(),
                    retrieval.keywordHits(),
                    prompt.included().size(),
                    retrieval.bestDistance()
            );
        }

        /** {@link System#nanoTime()} when preparation started: the origin of the request deadline. */
        public long startNanos() {
            return startNanos;
        }

        Long userId() {
            return userId;
        }

        Long repoId() {
            return repoId;
        }

        String question() {
            return question;
        }

        Repo repo() {
            return repo;
        }

        RetrievalResult retrieval() {
            return retrieval;
        }

        PromptBuilder.BuiltPrompt prompt() {
            return prompt;
        }

        /** Number of excerpts sent to the model, i.e. the highest valid citation id. */
        int excerptCount() {
            return prompt == null ? 0 : prompt.included().size();
        }
    }
}
