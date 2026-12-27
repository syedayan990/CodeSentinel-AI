package in.CodeSentinel.CodeSentinel_AI.rag;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * RAG retrieval settings ({@code app.rag.*}). Validated at binding time so a
 * misconfiguration fails application startup instead of individual requests.
 */
@ConfigurationProperties(prefix = "app.rag")
public record RagProperties(
        int vectorTopK,
        int keywordTopK,
        int finalTopK,
        int rrfK,
        double maxDistance,
        int maxContextChars,
        Fusion fusion,
        Excerpts excerpts,
        Integer maxCompletionTokens,
        String reasoningEffort,
        QueryRewrite queryRewrite,
        Integer deepMaxCompletionTokens,
        String deepReasoningEffort,
        Integer overviewFinalTopK,
        Integer overviewMaxContextChars,
        String deepModel
) {
    /** Phase I: excerpts sent for an overview question ({@code app.rag.overview-final-top-k}). */
    public static final int DEFAULT_OVERVIEW_FINAL_TOP_K = 16;

    /** Phase I: excerpt budget of an overview prompt ({@code app.rag.overview-max-context-chars}). */
    public static final int DEFAULT_OVERVIEW_MAX_CONTEXT_CHARS = 48_000;

    /** Default output cap of one RAG answer (answer-policy fix issue 7). */
    public static final int DEFAULT_MAX_COMPLETION_TOKENS = 2500;

    /** Default reasoning effort of the chat model. */
    public static final String DEFAULT_REASONING_EFFORT = "low";

    /** Phase H: output cap of OVERVIEW, FLOW and WHY answers ({@code app.rag.deep-max-completion-tokens}). */
    public static final int DEFAULT_DEEP_MAX_COMPLETION_TOKENS = 3500;

    /** Phase H: reasoning effort of OVERVIEW, FLOW and WHY answers ({@code app.rag.deep-reasoning-effort}). */
    public static final String DEFAULT_DEEP_REASONING_EFFORT = "medium";

    /** Values OpenAI accepts for {@code reasoning_effort}; blank means "do not send it". */
    static final java.util.Set<String> REASONING_EFFORTS = java.util.Set.of("minimal", "low", "medium", "high");

    @ConstructorBinding
    public RagProperties {
        requirePositive("app.rag.vector-top-k", vectorTopK);
        requirePositive("app.rag.keyword-top-k", keywordTopK);
        requirePositive("app.rag.final-top-k", finalTopK);
        if (rrfK < 0) {
            throw new IllegalArgumentException("app.rag.rrf-k must be zero or positive.");
        }
        // Cosine distance (pgvector <=>) ranges over [0, 2].
        if (!(maxDistance >= 0.0 && maxDistance <= 2.0)) {
            throw new IllegalArgumentException("app.rag.max-distance must be between 0 and 2.");
        }
        // Whether the budget fits a real excerpt is still checked by PromptBuilder per request.
        requirePositive("app.rag.max-context-chars", maxContextChars);
        if (fusion == null) {
            fusion = Fusion.DEFAULT;
        }
        if (excerpts == null) {
            excerpts = Excerpts.DEFAULT;
        }
        if (maxCompletionTokens == null) {
            maxCompletionTokens = DEFAULT_MAX_COMPLETION_TOKENS;
        }
        if (maxCompletionTokens < 1 || maxCompletionTokens > 32_000) {
            throw new IllegalArgumentException("app.rag.max-completion-tokens must be between 1 and 32000.");
        }
        if (reasoningEffort == null) {
            reasoningEffort = DEFAULT_REASONING_EFFORT;
        }
        reasoningEffort = reasoningEffort.strip().toLowerCase(java.util.Locale.ROOT);
        if (!reasoningEffort.isEmpty() && !REASONING_EFFORTS.contains(reasoningEffort)) {
            throw new IllegalArgumentException(
                    "app.rag.reasoning-effort must be one of " + REASONING_EFFORTS + " or empty.");
        }
        if (queryRewrite == null) {
            queryRewrite = QueryRewrite.DEFAULT;
        }
        if (deepMaxCompletionTokens == null) {
            deepMaxCompletionTokens = DEFAULT_DEEP_MAX_COMPLETION_TOKENS;
        }
        if (deepMaxCompletionTokens < 1 || deepMaxCompletionTokens > 32_000) {
            throw new IllegalArgumentException("app.rag.deep-max-completion-tokens must be between 1 and 32000.");
        }
        if (deepReasoningEffort == null) {
            deepReasoningEffort = DEFAULT_DEEP_REASONING_EFFORT;
        }
        deepReasoningEffort = deepReasoningEffort.strip().toLowerCase(java.util.Locale.ROOT);
        if (overviewFinalTopK == null) {
            overviewFinalTopK = Math.max(finalTopK, DEFAULT_OVERVIEW_FINAL_TOP_K);
        }
        requirePositive("app.rag.overview-final-top-k", overviewFinalTopK);
        if (overviewMaxContextChars == null) {
            overviewMaxContextChars = Math.max(maxContextChars, DEFAULT_OVERVIEW_MAX_CONTEXT_CHARS);
        }
        requirePositive("app.rag.overview-max-context-chars", overviewMaxContextChars);
        deepModel = deepModel == null ? "" : deepModel.strip();
        if (!deepReasoningEffort.isEmpty() && !REASONING_EFFORTS.contains(deepReasoningEffort)) {
            throw new IllegalArgumentException(
                    "app.rag.deep-reasoning-effort must be one of " + REASONING_EFFORTS + " or empty.");
        }
    }

    /** All settings up to Phase H's deep settings; Phase I's overview budget and deep model at their defaults. */
    public RagProperties(int vectorTopK, int keywordTopK, int finalTopK, int rrfK, double maxDistance,
                         int maxContextChars, Fusion fusion, Excerpts excerpts, Integer maxCompletionTokens,
                         String reasoningEffort, QueryRewrite queryRewrite, Integer deepMaxCompletionTokens,
                         String deepReasoningEffort) {
        this(vectorTopK, keywordTopK, finalTopK, rrfK, maxDistance, maxContextChars, fusion, excerpts,
                maxCompletionTokens, reasoningEffort, queryRewrite, deepMaxCompletionTokens, deepReasoningEffort,
                null, null, null);
    }

    /** Phase I: excerpts sent (after merging and the per-file cap): more for an overview question. */
    public int finalTopKFor(boolean overview) {
        return overview ? overviewFinalTopK : finalTopK;
    }

    /** Phase I: the prompt's excerpt budget: larger for an overview question. */
    public int maxContextCharsFor(boolean overview) {
        return overview ? overviewMaxContextChars : maxContextChars;
    }

    /** Phase I: the model of OVERVIEW / FLOW / WHY answers, or null for the configured model (the default). */
    public String deepModelOrNull() {
        return deepModel.isEmpty() ? null : deepModel;
    }

    /** All settings up to the query rewrite; Phase H's deep settings at their defaults. */
    public RagProperties(int vectorTopK, int keywordTopK, int finalTopK, int rrfK, double maxDistance,
                         int maxContextChars, Fusion fusion, Excerpts excerpts, Integer maxCompletionTokens,
                         String reasoningEffort, QueryRewrite queryRewrite) {
        this(vectorTopK, keywordTopK, finalTopK, rrfK, maxDistance, maxContextChars, fusion, excerpts,
                maxCompletionTokens, reasoningEffort, queryRewrite, null, null);
    }

    /** Phase H: the question types that get the deep output cap and reasoning effort. */
    public static boolean isDeep(QuestionIntent.Type type) {
        return type == QuestionIntent.Type.OVERVIEW || type == QuestionIntent.Type.FLOW
                || type == QuestionIntent.Type.WHY;
    }

    /** Phase H: {@code max_completion_tokens} of an answer of this type. */
    public int maxCompletionTokensFor(QuestionIntent.Type type) {
        return isDeep(type) ? deepMaxCompletionTokens : maxCompletionTokens;
    }

    /** Phase H: {@code reasoning_effort} of an answer of this type, or null when configured empty (not sent). */
    public String reasoningEffortFor(QuestionIntent.Type type) {
        String effort = isDeep(type) ? deepReasoningEffort : reasoningEffort;
        return effort.isEmpty() ? null : effort;
    }

    /** Phase H: the largest output cap any RAG answer may request (the budget's configured maximum). */
    public int maxCompletionTokensCeiling() {
        return Math.max(maxCompletionTokens, deepMaxCompletionTokens);
    }

    /** With fusion and excerpt blocks, output cap and reasoning effort; the default query rewrite. */
    public RagProperties(int vectorTopK, int keywordTopK, int finalTopK, int rrfK, double maxDistance,
                         int maxContextChars, Fusion fusion, Excerpts excerpts, Integer maxCompletionTokens,
                         String reasoningEffort) {
        this(vectorTopK, keywordTopK, finalTopK, rrfK, maxDistance, maxContextChars, fusion, excerpts,
                maxCompletionTokens, reasoningEffort, null);
    }

    /**
     * The search-query rewrite of Hinglish, term-less or follow-up questions ({@code app.rag.query-rewrite.*},
     * answer-policy fix issue 9; see {@link QueryRewriter}). Its own small request: model, output cap and reasoning
     * effort are set as request fields, never inherited from the answer's settings.
     *
     * @param enabled             default true
     * @param model               default {@code gpt-5.4-nano}
     * @param maxCompletionTokens default 150 (1..1000)
     * @param reasoningEffort     default {@code minimal}; empty = not sent (for a model that rejects it)
     * @param timeout             default 5s (100ms..30s); on timeout the original question is used
     */
    public record QueryRewrite(Boolean enabled, String model, Integer maxCompletionTokens, String reasoningEffort,
                               java.time.Duration timeout) {

        public static final QueryRewrite DEFAULT = new QueryRewrite(null, null, null, null, null);

        public QueryRewrite {
            enabled = enabled == null || enabled;
            model = model == null || model.isBlank() ? "gpt-5.4-nano" : model.strip();
            maxCompletionTokens = maxCompletionTokens == null ? 150 : maxCompletionTokens;
            if (maxCompletionTokens < 1 || maxCompletionTokens > 1000) {
                throw new IllegalArgumentException("app.rag.query-rewrite.max-completion-tokens must be 1..1000.");
            }
            reasoningEffort = reasoningEffort == null ? "minimal"
                    : reasoningEffort.strip().toLowerCase(java.util.Locale.ROOT);
            if (!reasoningEffort.isEmpty() && !REASONING_EFFORTS.contains(reasoningEffort)) {
                throw new IllegalArgumentException(
                        "app.rag.query-rewrite.reasoning-effort must be one of " + REASONING_EFFORTS + " or empty.");
            }
            timeout = timeout == null ? java.time.Duration.ofSeconds(5) : timeout;
            if (timeout.compareTo(java.time.Duration.ofMillis(100)) < 0
                    || timeout.compareTo(java.time.Duration.ofSeconds(30)) > 0) {
                throw new IllegalArgumentException("app.rag.query-rewrite.timeout must be between 100ms and 30s.");
            }
        }

        /** {@code reasoning_effort} to send, or null when configured empty. */
        public String reasoningEffortOrNull() {
            return reasoningEffort.isEmpty() ? null : reasoningEffort;
        }
    }

    /** Settings without an explicit fusion block (tests and older callers): {@link Fusion#DEFAULT}. */
    public RagProperties(int vectorTopK, int keywordTopK, int finalTopK, int rrfK, double maxDistance,
                         int maxContextChars) {
        this(vectorTopK, keywordTopK, finalTopK, rrfK, maxDistance, maxContextChars, Fusion.DEFAULT,
                Excerpts.DEFAULT);
    }

    /** With a fusion block and the default excerpt selection. */
    public RagProperties(int vectorTopK, int keywordTopK, int finalTopK, int rrfK, double maxDistance,
                         int maxContextChars, Fusion fusion) {
        this(vectorTopK, keywordTopK, finalTopK, rrfK, maxDistance, maxContextChars, fusion, Excerpts.DEFAULT);
    }

    /** With fusion and excerpt blocks, default output cap and reasoning effort. */
    public RagProperties(int vectorTopK, int keywordTopK, int finalTopK, int rrfK, double maxDistance,
                         int maxContextChars, Fusion fusion, Excerpts excerpts) {
        this(vectorTopK, keywordTopK, finalTopK, rrfK, maxDistance, maxContextChars, fusion, excerpts, null, null);
    }

    /** {@code reasoning_effort} to send, or null when configured empty (not sent). */
    public String reasoningEffortOrNull() {
        return reasoningEffort.isEmpty() ? null : reasoningEffort;
    }

    /**
     * Post-fusion excerpt selection ({@code app.rag.excerpts.*}, answer-policy fix issue 3; see
     * {@link ExcerptSelection}). Deterministic: no extra embedding or model call; RRF stays the ranking.
     *
     * @param mergeOverlaps   merge chunks of one file whose line ranges overlap or touch (same symbol, or no symbol)
     * @param maxPerFile      at most this many excerpts per file (pinned identifier hits are exempt); 0 = no cap
     * @param maxPerNamedFile the cap for a file or class the question names
     */
    public record Excerpts(boolean mergeOverlaps, int maxPerFile, int maxPerNamedFile) {

        public static final Excerpts DEFAULT = new Excerpts(true, 2, 4);

        /** No merging and no cap (the behaviour before the answer-policy fix). */
        public static final Excerpts NONE = new Excerpts(false, 0, 0);

        public Excerpts {
            if (maxPerFile < 0 || maxPerNamedFile < 0) {
                throw new IllegalArgumentException("app.rag.excerpts caps must be zero or positive.");
            }
            if (maxPerFile > 0 && maxPerNamedFile < maxPerFile) {
                throw new IllegalArgumentException(
                        "app.rag.excerpts.max-per-named-file must be at least max-per-file.");
            }
        }
    }

    /**
     * How the three retrieval channels are combined ({@code app.rag.fusion.*}); see {@link CandidateFusion}.
     *
     * @param keywordWeight             weight of a keyword rank in reciprocal rank fusion (vector and identifier = 1)
     * @param keywordRequiresVector     keyword matches only count for chunks the vector or identifier channel also found
     * @param maxChunksPerFile          first-pass limit per file and one chunk per symbol (0 = no limit); free slots are
     *                                  back-filled, so the final list never gets shorter because of it
     * @param dropRedundantTypeOverview skip a type's overview chunk when one of its methods is selected
     */
    public record Fusion(double keywordWeight, boolean keywordRequiresVector, int maxChunksPerFile,
                         boolean dropRedundantTypeOverview) {

        /** Equal-weight reciprocal rank fusion without any selection rules (the behaviour before Milestone 2). */
        public static final Fusion LEGACY = new Fusion(1.0, false, 0, false);

        /** The default when {@code app.rag.fusion} is not configured. */
        public static final Fusion DEFAULT = LEGACY;

        public Fusion {
            if (!(keywordWeight >= 0.0 && keywordWeight <= 1.0)) {
                throw new IllegalArgumentException("app.rag.fusion.keyword-weight must be between 0 and 1.");
            }
            if (maxChunksPerFile < 0) {
                throw new IllegalArgumentException("app.rag.fusion.max-chunks-per-file must be zero or positive.");
            }
        }
    }

    private static void requirePositive(String name, int value) {
        if (value < 1) {
            throw new IllegalArgumentException(name + " must be at least 1.");
        }
    }
}
