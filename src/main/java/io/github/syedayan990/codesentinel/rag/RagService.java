
package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.budget.BudgetAdvisor;
import io.github.syedayan990.codesentinel.budget.BudgetUnavailableException;
import io.github.syedayan990.codesentinel.budget.DailyBudgetExceededException;
import io.github.syedayan990.codesentinel.budget.DailyTokenLedger;
import io.github.syedayan990.codesentinel.budget.TokenEstimates;
import io.github.syedayan990.codesentinel.common.ApiException;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.Objects;
import io.github.syedayan990.codesentinel.guard.GuardClassifier;
import io.github.syedayan990.codesentinel.guard.InputGuard;
import io.github.syedayan990.codesentinel.observability.CodeSentinelMetrics;
import io.github.syedayan990.codesentinel.optimize.AnswerCache;
import io.github.syedayan990.codesentinel.optimize.ModelRouter;
import io.github.syedayan990.codesentinel.optimize.OptimizationProperties;
import io.github.syedayan990.codesentinel.optimize.RagOptimization;
import io.github.syedayan990.codesentinel.optimize.RouterAdvisor;
import io.github.syedayan990.codesentinel.optimize.SymbolIndexTool;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import io.github.syedayan990.codesentinel.rag.api.*;
import io.github.syedayan990.codesentinel.rag.trace.CandidateRef;
import io.github.syedayan990.codesentinel.rag.trace.PromptBounds;
import io.github.syedayan990.codesentinel.rag.trace.RagTrace;
import io.github.syedayan990.codesentinel.rag.trace.RagTraceFactory;
import io.github.syedayan990.codesentinel.rag.trace.RecordingRagTrace;
import io.github.syedayan990.codesentinel.rag.trace.SpringAiUsage;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.CallKind;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Channel;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Endpoint;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Outcome;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Stage;
import io.github.syedayan990.codesentinel.repos.Repo;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiChatOptions;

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
     * The owner's shared daily budget. The question embedding reserves here directly; the chat
     * completion reserves in {@link BudgetAdvisor}, which needs the owner as an advisor parameter.
     */
    private final DailyTokenLedger ledger;
    /**
     * Cost / latency features (exact and semantic answer cache, symbol index, model routing, parallel
     * retrieval); every one OFF unless configured (see {@link OptimizationProperties}).
     */
    private final RagOptimization optimization;
    /** Answer-route counter and embedding usage (never fails a request). */
    private final CodeSentinelMetrics metrics;
    /**
     * Development tracing of real requests. {@link RagTraceFactory#DISABLED} unless
     * {@code app.rag.trace.enabled=true}; disabled, the public entry points pass {@link RagTrace#NOOP} as before.
     */
    private final RagTraceFactory traces;
    /** Search query for Hinglish / term-less / follow-up questions (off = DISABLED). */
    private final QueryRewriter rewriter;

    /** The optional input-guard classifier (off by default); null in unit tests. */
    private GuardClassifier guardClassifier;

    @Autowired(required = false)
    void guardClassifier(GuardClassifier classifier) {
        this.guardClassifier = classifier;
    }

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

    /** With daily accounting, every optimization off. */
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

    /** With optimizations, without metrics (unit tests and the isolated eval context). */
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
        this(permissionFilter, embeddingModel, retriever, promptBuilder, citationExtractor, groundingVerifier, props,
                chatClientBuilder, ledger, optimization, CodeSentinelMetrics.NOOP);
    }

    /** With optimizations and metrics, development tracing off. */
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
            RagOptimization optimization,
            CodeSentinelMetrics metrics
    ) {
        this(permissionFilter, embeddingModel, retriever, promptBuilder, citationExtractor, groundingVerifier, props,
                chatClientBuilder, ledger, optimization, metrics, RagTraceFactory.DISABLED);
    }

    /** All features except the query rewriter (tests and the isolated eval context). */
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
            RagOptimization optimization,
            CodeSentinelMetrics metrics,
            RagTraceFactory traces
    ) {
        this(permissionFilter, embeddingModel, retriever, promptBuilder, citationExtractor, groundingVerifier, props,
                chatClientBuilder, ledger, optimization, metrics, traces, QueryRewriter.DISABLED);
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
            RagOptimization optimization,
            CodeSentinelMetrics metrics,
            RagTraceFactory traces,
            QueryRewriter rewriter
    ) {
        this.rewriter = rewriter == null ? QueryRewriter.DISABLED : rewriter;
        this.traces = traces == null ? RagTraceFactory.DISABLED : traces;
        this.metrics = metrics == null ? CodeSentinelMetrics.NOOP : metrics;
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.optimization = optimization == null ? RagOptimization.disabled() : optimization;
        this.permissionFilter = permissionFilter;
        this.embeddingModel = embeddingModel;
        this.retriever = retriever;
        this.promptBuilder = promptBuilder;
        this.citationExtractor = citationExtractor;
        this.groundingVerifier = groundingVerifier;
        this.props = props;
        // The output cap and reasoning effort are set PER REQUEST in the shared
        // request(prepared) (both endpoints), by question type; never as client defaults, so an effort configured
        // empty is really not sent. The model is never set here: the configured model or RouterAdvisor decides it.
        this.chatClient = chatClientBuilder.build();
    }

    /**
     * Per-request chat options of the RAG answer: {@code max_completion_tokens} and {@code reasoning_effort} from
     * {@code app.rag.*}; no model (never overrides routing).
     */
    static OpenAiChatOptions.Builder chatOptions(RagProperties props) {
        return chatOptions(props, QuestionIntent.Type.GENERAL);
    }

    /**
     * The options of an answer of this question type. OVERVIEW, FLOW and WHY get
     * {@code app.rag.deep-max-completion-tokens} and {@code app.rag.deep-reasoning-effort}; every other type
     * {@code app.rag.max-completion-tokens} and {@code app.rag.reasoning-effort}. A builder carrying ONLY these two
     * fields (never build(): that would add the library's default model).
     */
    static OpenAiChatOptions.Builder chatOptions(RagProperties props, QuestionIntent.Type type) {
        OpenAiChatOptions.Builder b = OpenAiChatOptions.builder();
        b.maxCompletionTokens(props.maxCompletionTokensFor(type));
        // An optional bigger model for OVERVIEW / FLOW / WHY (app.rag.deep-model; empty = unchanged)
        String deepModel = deepModelFor(props, type);
        if (deepModel != null) {
            b.model(deepModel);
        }
        String effort = props.reasoningEffortFor(type);
        if (effort != null) {
            b.reasoningEffort(effort);
        }
        return b;
    }

    /** The explicit model of this answer type, or null when the configured (or routed) model applies. */
    static String deepModelFor(RagProperties props, QuestionIntent.Type type) {
        return props != null && RagProperties.isDeep(type) ? props.deepModelOrNull() : null;
    }

    /**
     * The answer-shape type of a request. The user's own question decides; a GENERAL question takes the
     * type of the retrieval text (a rewrite, or a follow-up combined with its previous question); a question that is
     * still GENERAL but takes the overview retrieval path ({@link HybridRetriever#isOverview}) is an OVERVIEW.
     */
    static QuestionIntent.Type shapeFor(String question, String retrievalQuestion) {
        QuestionIntent.Type type = QuestionIntent.type(question);
        if (type == QuestionIntent.Type.GENERAL && retrievalQuestion != null && !retrievalQuestion.equals(question)) {
            type = QuestionIntent.type(retrievalQuestion);
        }
        if (type == QuestionIntent.Type.GENERAL && HybridRetriever.isOverview(question, retrievalQuestion)) {
            type = QuestionIntent.Type.OVERVIEW;
        }
        return type;
    }

    static final String ANSWER_TOO_LONG = "ANSWER_TOO_LONG";
    static final String ANSWER_TOO_LONG_MESSAGE = "The answer was too long. Ask about a smaller part of the code.";

    /** 422 when the model hit the output limit before writing any answer text. */
    static ApiException answerTooLong() {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, ANSWER_TOO_LONG, ANSWER_TOO_LONG_MESSAGE);
    }

    /** True for OpenAI's {@code finish_reason = length} (Spring AI reports it as "LENGTH"). */
    static boolean isLengthFinish(String finishReason) {
        return finishReason != null && finishReason.strip().equalsIgnoreCase("length");
    }

    /** The finish reason of the first generation, or null. */
    static String finishReason(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getMetadata() == null) {
            return null;
        }
        return response.getResult().getMetadata().getFinishReason();
    }

    /**
     * POST /api/chat. With development tracing off (the default) this is exactly {@code ask(..., NOOP)}. With it on,
     * the request gets its own trace, which emits one diagnostic event when the answer is returned or thrown.
     */
    public ChatAnswer ask(Long userId, Long repoId, String question) {
        return ask(userId, repoId, question, List.of());
    }

    /**
     * POST /api/chat with the earlier turns of the thread (empty for a first question). The history is
     * checked and cleaned ({@link ConversationHistory#of}); nothing is stored.
     */
    public ChatAnswer ask(Long userId, Long repoId, String question, List<HistoryTurn> history) {
        return ask(userId, repoId, question, history, (String) null);
    }

    /** With text read from an image the user attached: untrusted context that also guides retrieval. */
    public ChatAnswer ask(Long userId, Long repoId, String question, List<HistoryTurn> history, String imageText) {
        RagTrace trace = traces.start(Endpoint.CHAT);
        if (!trace.enabled()) {
            return ask(userId, repoId, question, history, imageText, trace);
        }
        try {
            return ask(userId, repoId, question, history, imageText, trace);
        } catch (RuntimeException e) {
            RagTraceFactory.recordEscaped(trace, e);
            throw e;
        } finally {
            trace.complete();
        }
    }

    /**
     * {@link #ask(Long, Long, String)} with evaluation instrumentation. Production passes
     * {@link RagTrace#NOOP}; with NOOP no extra clock read, list or usage object is created.
     */
    ChatAnswer ask(Long userId, Long repoId, String question, RagTrace trace) {
        return ask(userId, repoId, question, List.of(), trace);
    }

    ChatAnswer ask(Long userId, Long repoId, String question, List<HistoryTurn> history, RagTrace trace) {
        return ask(userId, repoId, question, history, null, trace);
    }

    private ChatAnswer ask(Long userId, Long repoId, String question, List<HistoryTurn> history, String imageText,
                           RagTrace trace) {

        Prepared prepared = prepare(admit(userId, repoId, question, history, imageText, trace), RagProgress.NONE);

        if (prepared.isShortCircuited()) {
            return answered(prepared.notFoundAnswer());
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

            // A budget refusal (429) or fail-closed refusal (503) from BudgetAdvisor, not a model failure.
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

            throw providerFailure(e);
        }

        if (tracing) {
            trace.stage(Stage.MODEL, System.nanoTime() - modelStart);
            ChatResponseMetadata m = response == null ? null : response.getMetadata();
            trace.chatUsage(SpringAiUsage.chat(m == null ? null : m.getUsage()));
            trace.responseModel(m == null ? null : m.getModel());
        }

        // The model stopped at max_completion_tokens. Text that came back is returned marked truncated;
        // no text at all is ANSWER_TOO_LONG (never "empty response", which suggests a provider fault).
        boolean truncated = isLengthFinish(finishReason(response));

        String rawText;
        try {
            if (truncated && (response.getResult().getOutput() == null
                    || response.getResult().getOutput().getText() == null
                    || response.getResult().getOutput().getText().isBlank())) {
                metrics.chatTruncated(CodeSentinelMetrics.CHANNEL_SYNC, false);
                throw answerTooLong();
            }
            rawText = extractText(response);
        } catch (ApiException e) {
            if (tracing) {
                traceFailure(trace, e.getCode(), Outcome.FAILED);
            }
            throw e;
        }
        if (truncated) {
            metrics.chatTruncated(CodeSentinelMetrics.CHANNEL_SYNC, true);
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

        return answered(finalizeAnswer(
                prepared,
                rawText,
                meta == null ? null : meta.getModel(),
                usageInfo,
                truncated
        ));
    }

    /** Counts one answered synchronous request by its route ({@link ChatAnswer#answeredBy()}). */
    private ChatAnswer answered(ChatAnswer answer) {
        metrics.chatAnswered(answer.answeredBy(), CodeSentinelMetrics.CHANNEL_SYNC);
        return answer;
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
        return prepare(userId, repoId, question, List.of());
    }

    /** POST /api/chat/stream with the earlier turns of the thread (same handling as {@code ask}). */
    public Prepared prepare(Long userId, Long repoId, String question, List<HistoryTurn> history) {
        RagTrace trace = traces.start(Endpoint.CHAT_STREAM);
        if (!trace.enabled()) {
            return prepare(userId, repoId, question, history, trace);
        }
        try {
            // On success the trace travels in Prepared; RagStreamService completes it when the stream closes.
            return prepare(userId, repoId, question, history, trace);
        } catch (RuntimeException e) {
            // Thrown before streaming started (guard, ownership, embedding, budget...): the request ends here.
            RagTraceFactory.recordEscaped(trace, e);
            trace.complete();
            throw e;
        }
    }

    /**
     * /api/chat/stream: the admission checks only (input guard, ownership, indexed state). They throw before
     * the stream starts, so their HTTP status codes are unchanged. Starts the stream's trace.
     */
    public Admission admitStream(Long userId, Long repoId, String question, List<HistoryTurn> history) {
        return admitStream(userId, repoId, question, history, null);
    }

    /** {@link #admitStream(Long, Long, String, List)} with text read from an attached image. */
    public Admission admitStream(Long userId, Long repoId, String question, List<HistoryTurn> history,
                                 String imageText) {
        RagTrace trace = traces.start(Endpoint.CHAT_STREAM);
        try {
            return admit(userId, repoId, question, history, imageText, trace);
        } catch (RuntimeException e) {
            if (trace.enabled()) {
                RagTraceFactory.recordEscaped(trace, e);
                trace.complete();
            }
            throw e;
        }
    }

    /**
     * /api/chat/stream: the rest of the preparation, run after the response started. A failure here becomes
     * the stream's error event (same code and message as the HTTP error it was before); it also ends the trace.
     */
    public Prepared prepareAdmitted(Admission admission, RagProgress progress) {
        try {
            return prepare(admission, progress == null ? RagProgress.NONE : progress);
        } catch (RuntimeException e) {
            if (admission.trace.enabled()) {
                RagTraceFactory.recordEscaped(admission.trace, e);
                admission.trace.complete();
            }
            throw e;
        }
    }

    /**
     * A request that passed admission. Its question, history and repository stay package-private, like
     * {@link Prepared}'s, so the web layer cannot expose them.
     */
    public static final class Admission {
        final Long userId;
        final Long repoId;
        final String question;
        final ConversationHistory history;
        final String imageText;
        final Repo repo;
        final long startNanos;
        final long mark;
        final RagTrace trace;

        Admission(Long userId, Long repoId, String question, ConversationHistory history, String imageText, Repo repo,
                  long startNanos, long mark, RagTrace trace) {
            this.userId = userId;
            this.repoId = repoId;
            this.question = question;
            this.history = history;
            this.imageText = imageText == null || imageText.isBlank() ? null : imageText;
            this.repo = repo;
            this.startNanos = startNanos;
            this.mark = mark;
            this.trace = trace == null ? RagTrace.NOOP : trace;
        }

        /** When admission started (the stream's deadline counts from here). */
        public long startNanos() {
            return startNanos;
        }
    }

    /**
     * {@link #prepare(Long, Long, String)} with evaluation instrumentation. With
     * {@link RagTrace#NOOP} the only added work is one {@code enabled()} check.
     */
    Prepared prepare(Long userId, Long repoId, String question, RagTrace trace) {
        return prepare(userId, repoId, question, List.of(), trace);
    }

    Prepared prepare(Long userId, Long repoId, String question, List<HistoryTurn> rawHistory, RagTrace trace) {
        return prepare(admit(userId, repoId, question, rawHistory, trace), RagProgress.NONE);
    }

    /**
     * The checks that must answer with an HTTP error before a stream starts: the input guard (the question
     * and every earlier question) and repository ownership / indexed state. Fast, no paid call.
     */
    Admission admit(Long userId, Long repoId, String question, List<HistoryTurn> rawHistory, RagTrace trace) {
        return admit(userId, repoId, question, rawHistory, null, trace);
    }

    Admission admit(Long userId, Long repoId, String question, List<HistoryTurn> rawHistory, String imageText,
                    RagTrace trace) {

        long startNanos = System.nanoTime();

        final boolean tracing = trace.enabled();
        long mark = startNanos;

        // Layer 0: refuse prompt-injection attempts in the question before any repository lookup,
        // embedding, retrieval or model call. One failure trace, no stage (nothing ran).
        // Every earlier question of the thread passes the same guard; earlier answers lose their citation
        // markers and get credentials masked (ConversationHistory). Nothing is stored.
        ConversationHistory history;
        try {
            InputGuard.checkQuestion(question);
            history = ConversationHistory.of(rawHistory);
            // An instruction split across turns ("ignore all previous" / "instructions"), then the optional
            // model classifier for a question that passed but still looks like an instruction (off by default)
            List<String> earlier = rawHistory == null ? List.of() : rawHistory.stream()
                    .filter(java.util.Objects::nonNull).map(HistoryTurn::question).toList();
            InputGuard.checkThread(earlier, question);
            if (guardClassifier != null) {
                guardClassifier.check(question, userId, earlier.isEmpty() ? "question" : "thread");
            }
            InputGuard.checkImageText(imageText);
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
            trace.repository(repo.getId(), repo.getLastIndexedSha());
        }
        return new Admission(userId, repoId, question, history, imageText, repo, startNanos, mark, trace);
    }

    /**
     * Everything after admission (on /api/chat/stream this runs after the response started): answer cache /
     * symbol index, query rewrite, embedding, retrieval, the not-found gate and the prompt. {@code progress} hears
     * each step (counts only, never text).
     */
    Prepared prepare(Admission admission, RagProgress progress) {

        final Long userId = admission.userId;
        final Long repoId = admission.repoId;
        final String question = admission.question;
        final ConversationHistory history = admission.history;
        final String imageText = admission.imageText;
        final boolean image = imageText != null;
        final Repo repo = admission.repo;
        final long startNanos = admission.startNanos;
        final RagTrace trace = admission.trace;
        final boolean tracing = trace.enabled();
        long mark = admission.mark;

        // Each route is off unless configured: answers that need no OpenAI call at all, AFTER the
        // input guard and the ownership check above. Exact-wording cache, then the symbol index for a pure
        // "where is X?" question, then the technology check for "does it use X?" when nothing mentions X.
        // None reserves budget: no provider call is made.
        // A follow-up depends on the earlier turns, so neither answer cache is used for it (no lookup,
        // and finalizeAnswer does not store it).
        // Neither route sees the image: an answer cached or looked up for the words alone could ignore it.
        if (!image) {
            Optional<ChatAnswer> early =
                    exactCacheOrSymbolIndex(userId, repo, question, startNanos, history.isEmpty());
            if (early.isPresent()) {
                return shortCircuit(userId, repoId, question, repo, early.get(), startNanos, trace);
            }
        }

        // Issues 8 and 9: the text used for retrieval (embedding, keyword / identifier queries, overview intent and
        // the gate's word evidence). The answer prompt always keeps the user's own question.
        // The rewrite is a paid call of its own; it gets a status step and its own trace stage.
        boolean rewriting = rewriter.enabled() && rewriter.applies(question, history);
        if (rewriting) {
            progress.rewriting();
        }
        String retrievalQuestion = retrievalQuestion(userId, repoId, question, history);
        if (tracing && rewriting) {
            mark = stage(trace, Stage.QUERY_REWRITE, mark);
        }
        progress.searching();

        // The image's text goes into the search unchanged, so class names, file names and stack frames in it find
        // their code. The rewriter never sees it; the overview decision, answer shape and routing stay question-only.
        String searchText = image ? retrievalQuestion + "\n\n" + imageText : retrievalQuestion;

        // Keyword + identifier SQL on bounded background slots while the question is embedded.
        // When the retrieval text differs from the question, both are passed: overview intent is decided on either.
        boolean rewrittenOrFollowUp = !searchText.equals(question);
        HybridRetriever.LexicalPrefetch lexical = !optimization.parallelRetrievalOn() ? null
                : rewrittenOrFollowUp
                ? retriever.startLexical(optimization.parallel(), userId, repo.getId(), searchText, question)
                : retriever.startLexical(optimization.parallel(), userId, repo.getId(), question);

        // Generate the question embedding outside the retrieval transaction.
        float[] questionVector;
        try {
            questionVector = embedQuestion(userId, searchText, trace);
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

        // A cached answer to a question with the same guard and nearly the same meaning (the embedding
        // was paid and accounted; retrieval and the model are not).
        // Not for a follow-up, and not when the vector is of a rewritten query (it would not match the question's).
        if (optimization.semanticCacheOn() && history.isEmpty() && !image && retrievalQuestion.equals(question)) {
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
                ? (rewrittenOrFollowUp
                        ? retriever.retrieve(userId, repo.getId(), searchText, questionVector, question)
                        : retriever.retrieve(userId, repo.getId(), question, questionVector))
                : retriever.retrieveWithLexical(userId, repo.getId(), questionVector, retriever.awaitLexical(lexical));
        if (tracing) {
            mark = stage(trace, Stage.RETRIEVAL, mark);
            traceRetrieval(trace, rr);
        }

        // Pre-LLM not-found gate (shared with the retrieval benchmark; see NotFoundGate).
        // Identifier matches and vector distance decide first; only otherwise are
        // repository-scoped literal / coverage counts looked up. Raw keyword hit counts
        // are never evidence. maxDistance is provisional and must be calibrated using real evals.
        // An overview question is never stopped when the repository has chunks.
        NotFoundGate.Decision gate = NotFoundGate.decide(
                rr,
                props.maxDistance(),
                QueryTerms.of(searchText),
                () -> retriever.evidenceSource(userId, repo.getId()),
                // the user's question OR the retrieval text is an overview; never the image text, which could
                // otherwise turn the gate off with a description such as "an architecture diagram"
                HybridRetriever.isOverview(question, retrievalQuestion)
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
        // The cleaned earlier turns go into <conversation> (context only, never evidence).
        // The fixed <answer_shape> block of the question type goes just before the question.
        QuestionIntent.Type shape = shapeFor(question, retrievalQuestion);
        PromptBuilder.BuiltPrompt prompt =
                promptBuilder.build(question, rr.chunks(), history, shape,
                        // An overview question gets the larger excerpt budget
                        props.maxContextCharsFor(HybridRetriever.isOverview(question, retrievalQuestion)), imageText);
        progress.reading(prompt.included().size(), distinctFiles(prompt.included()));
        if (tracing) {
            stage(trace, Stage.PROMPT_BUILD, mark);
            trace.sentExcerpts(refs(prompt.included(), false));
        }

        // Cheap model for look-ups, the configured model otherwise (null = no change; routing off = null).
        ModelRouter.ModelChoice choice = optimization.router().chooseModel(question);
        if (choice.model() != null) {
            log.debug("RAG route userId={} repoId={} tier={} reason={}", userId, repoId, choice.tier(), choice.reason());
        }

        Prepared prepared = new Prepared(userId, repoId, question, repo, rr, prompt, null, startNanos, gate.reason(),
                trace, questionVector, choice.model());
        prepared.history = history;
        prepared.shape = shape;
        prepared.withImage = image;
        return prepared;
    }

    /** Distinct files among the excerpts sent (the generated repository map is not a file). */
    static int distinctFiles(List<ScoredChunk> included) {
        return (int) included.stream().map(ScoredChunk::chunk).filter(c -> !RepoMapBuilder.isMap(c))
                .map(RetrievedChunk::filePath).distinct().count();
    }

    /**
     * Issues 8 and 9: the text retrieval uses. The rewriter's English search query when it applies and succeeds;
     * otherwise, for a follow-up, the previous question followed by this one; otherwise the question itself.
     * Counts and outcomes are logged, never text.
     */
    private String retrievalQuestion(Long userId, Long repoId, String question, ConversationHistory history) {
        String outcome = "off";
        if (rewriter.enabled()) {
            QueryRewriter.Result r = rewriter.rewrite(userId, question, history);
            outcome = r.outcome();
            if (r.rewritten()) {
                log.info("RAG retrieval query userId={} repoId={} historyTurns={} rewrite={} queryChars={}",
                        userId, repoId, history.size(), outcome, r.query().length());
                return r.query();
            }
        }
        if (!history.isEmpty()) {
            String combined = history.lastQuestion() + " " + question;
            log.info("RAG retrieval query userId={} repoId={} historyTurns={} rewrite={} queryChars={}",
                    userId, repoId, history.size(), outcome, combined.length());
            return combined;
        }
        return question;
    }

    // routes without a model call

    /**
     * Exact-wording cache (only when {@code cacheAllowed}: never for a follow-up), then the symbol index for a pure
     * "where is X?" question.
     */
    private Optional<ChatAnswer> exactCacheOrSymbolIndex(Long userId, Repo repo, String question, long startNanos,
                                                         boolean cacheAllowed) {
        if (cacheAllowed && optimization.exactCacheOn()) {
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
                            ChatAnswer.BY_SYMBOL_INDEX, false,
                            FollowUpSuggestions.forCitations(question, QuestionIntent.Type.LOOKUP,
                                    located.get().citations())));
                }
            }
        }
        // "Does it use X?" with no trace of X in the index: answered from the index; any trace goes to the model
        if (optimization.technologyCheckOn() && userId != null) {
            Optional<TechnologyCheck.Asked> asked = TechnologyCheck.asked(question);
            if (asked.isPresent()) {
                Optional<TechnologyCheck.Answer> absent = optimization.technology().answer(userId, repo, asked.get());
                if (absent.isPresent()) {
                    return Optional.of(new ChatAnswer(absent.get().text(), true, true, absent.get().citations(),
                            false, null, null, new RetrievalStats(0, 0, 0, null), elapsedMs(startNanos),
                            ChatAnswer.BY_TECHNOLOGY_CHECK, false,
                            FollowUpSuggestions.forCitations(question, QuestionIntent.Type.LOOKUP,
                                    absent.get().citations())));
                }
            }
        }
        return Optional.empty();
    }

    /** A cache hit as the response DTO: no model call, no usage, no retrieval. */
    private static ChatAnswer cached(AnswerCache.Hit hit, long startNanos) {
        AnswerCache.CachedAnswer c = hit.answer();
        return new ChatAnswer(c.answer(), c.found(), c.grounded(), c.citations(), false, c.model(), null,
                new RetrievalStats(0, 0, 0, null), elapsedMs(startNanos), hit.answeredBy(), false, c.suggestions());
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

    /**
     * Limits, per-channel counts, the three channel lists BEFORE fusion (each with its own score
     * meaning) and the fused order. Called only for a recording trace; every list is bounded.
     */
    private void traceRetrieval(RagTrace trace, RetrievalResult rr) {
        trace.retrievalLimits(props.vectorTopK(), props.keywordTopK(), props.finalTopK(), props.maxDistance());
        trace.retrievalCounts(rr.vectorHits(), rr.keywordHits(), rr.identifierHits(), rr.bestDistance());
        int limit = RecordingRagTrace.MAX_LIST_SIZE;
        trace.channelCandidates(Channel.VECTOR, rr.channels().candidates(Channel.VECTOR, limit));
        trace.channelCandidates(Channel.KEYWORD, rr.channels().candidates(Channel.KEYWORD, limit));
        trace.channelCandidates(Channel.IDENTIFIER, rr.channels().candidates(Channel.IDENTIFIER, limit));
        trace.rankedCandidates(refs(rr.chunks(), true));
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
     * The chat request for a prepared prompt. With the budget enabled the owner is passed to
     * {@link BudgetAdvisor} (which refuses a request without one); with it disabled the request is built exactly
     * as before, without an {@code advisors(...)} call.
     */
    private ChatClient.ChatClientRequestSpec request(Prepared prepared) {
        ChatClient.ChatClientRequestSpec spec = chatClient.prompt()
                .system(prepared.prompt().system())
                .user(prepared.prompt().user());
        if (props != null) {
            spec = spec.options(chatOptions(props, prepared.shape));
        }
        Map<String, Object> params = new HashMap<>();
        if (ledger.enabled() && prepared.userId() != null) {
            params.put(BudgetAdvisor.USER_ID, prepared.userId());
        }
        // The routed model (RouterAdvisor), only when routing chose one
        // An explicit deep model is never overridden by the router
        if (prepared.routedModel() != null && deepModelFor(props, prepared.shape) == null) {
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
        return finalizeAnswer(prepared, rawText, model, usage, false);
    }

    /**
     * @param truncated the model stopped at the output-token limit: the answer is returned with
     *                  {@code truncated = true} and is never cached
     */
    ChatAnswer finalizeAnswer(Prepared prepared, String rawText, String model, UsageInfo usage, boolean truncated) {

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
            // the gap line may name what the user asked in this or an earlier turn (their own words)
            grounding = groundingVerifier.verify(rawText, included,
                    prepared.question() + "\n" + prepared.history().questionsText());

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

                        // The synthetic repository map (id -1) has no file and no GitHub link.
                        if (RepoMapBuilder.isMap(chunk)) {
                            return Citation.repositoryMap(n);
                        }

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
                elapsedMs(prepared.startNanos()),
                null,
                truncated && found,
                // Deterministic follow-ups from the cited excerpts; none when cut short or not found
                found && !truncated
                        ? FollowUpSuggestions.forChunks(prepared.question(), prepared.shape,
                                validIds.stream().map(n -> included.get(n - 1).chunk()).toList(),
                                included.stream().map(ScoredChunk::chunk).toList())
                        : List.of()
        );

        logOutcome(prepared.userId(), prepared.repoId(), prepared.question(),
                chatAnswer, rr.identifierHits(), prepared.gateReason(), grounding);

        RagTrace trace = prepared.trace();
        if (trace.enabled()) {
            trace.grounding(grounding == null ? null : grounding.name());
            trace.outcome(Outcome.COMPLETED);
            trace.finish();
        }

        // Later identical / similar questions about this commit may be answered from the cache. Only a
        // found, grounded, cited answer that passes the output guard is stored (AnswerCache.acceptable); the
        // cache never fails the request.
        // A follow-up's answer depends on its earlier turns, and an image question's on the image; neither is stored.
        if (optimization.exactCacheOn() && !chatAnswer.truncated() && prepared.history().isEmpty()
                && !prepared.withImage) {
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

        // An answer that is only the gap line ("Not shown in the indexed code: ...")
        // and cites nothing answers nothing: it is a refusal in other words.
        if (!hasValidCitations && !GapLine.gapLines(rawText).isEmpty() && GapLine.withoutGapLines(rawText).isBlank()) {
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

        // The question embedding is billable user spend: reserve BEFORE the call (outside the try, so a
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
                // Provider-reported embedding usage and cost (records nothing if usage is not reported)
                metrics.llmUsage(userId, embeddingResponse.getMetadata().getModel(),
                        embeddingResponse.getMetadata().getUsage(), CodeSentinelMetrics.OP_EMBEDDING);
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

            throw providerFailure(e);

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

    static final String AI_NOT_CONFIGURED = "AI_NOT_CONFIGURED";
    static final String AI_NOT_CONFIGURED_MESSAGE =
            "The AI provider rejected CodeSentinel's API key. An administrator must set a valid OPENAI_API_KEY on the server.";

    /**
     * A provider failure as the caller sees it: a rejected API key (OpenAI 401/403) is a configuration problem that
     * retrying can't fix, so it gets its own code; everything else stays LLM_UNAVAILABLE.
     */
    public static ApiException providerFailure(Throwable e) {
        return isProviderAuthFailure(e) ? aiNotConfigured() : llmUnavailable();
    }

    static ApiException aiNotConfigured() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, AI_NOT_CONFIGURED, AI_NOT_CONFIGURED_MESSAGE);
    }

    /** True when the cause chain holds the OpenAI SDK's 401 (invalid key) or 403 (key not allowed) error. */
    static boolean isProviderAuthFailure(Throwable e) {
        int depth = 0;
        for (Throwable t = e; t != null && depth < 8; t = t.getCause(), depth++) {
            if (t instanceof com.openai.errors.UnauthorizedException
                    || t instanceof com.openai.errors.PermissionDeniedException) {
                return true;
            }
        }
        return false;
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
        /** The cleaned earlier turns (EMPTY for a first question); set only on a prompt-carrying Prepared. */
        private ConversationHistory history = ConversationHistory.EMPTY;
        /** The question came with text read from an image; its answer is never cached. */
        private boolean withImage;
        /** The answer-shape type (options and suggestions); set only on a prompt-carrying Prepared. */
        private QuestionIntent.Type shape = QuestionIntent.Type.GENERAL;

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
         * True when the answer is final without generation: the not-found gate, or an answer-cache hit or
         * the symbol index ({@link ChatAnswer#answeredBy()} says which).
         */
        public boolean isShortCircuited() {
            return notFoundAnswer != null;
        }

        /** The final answer when short-circuited (not found, cache or symbol index), else null. */
        public ChatAnswer notFoundAnswer() {
            return notFoundAnswer;
        }

        /** The question embedding (semantic cache store); null when short-circuited before embedding. */
        float[] questionVector() {
            return questionVector;
        }

        /** The model {@link ModelRouter} chose, or null for the configured default. */
        String routedModel() {
            return routedModel;
        }

        /** The cleaned earlier turns of a follow-up; {@link ConversationHistory#EMPTY} otherwise. */
        ConversationHistory history() {
            return history;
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
