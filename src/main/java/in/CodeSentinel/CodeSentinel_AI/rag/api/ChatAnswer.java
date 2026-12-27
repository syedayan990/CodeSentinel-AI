
package in.CodeSentinel.CodeSentinel_AI.rag.api;

import java.util.List;

/**
 * The answer to one RAG question ({@code POST /api/chat}).
 *
 * @param answeredBy Part 10: which route produced the answer: {@value #BY_LLM} (the model was called),
 *                   {@value #BY_NOT_FOUND_GATE} (the pre-LLM not-found gate), {@value #BY_CACHE} /
 *                   {@value #BY_SEMANTIC_CACHE} (answer cache) or {@value #BY_SYMBOL_INDEX} (symbol index); the last
 *                   four make no model call. When not given (null or blank, including the pre-Part-10 9-argument
 *                   constructor and JSON without the field) it follows from {@code llmCalled}.
 * @param truncated  answer-policy fix issue 7: the model stopped at the output-token limit
 *                   ({@code finish_reason = length}); the text is what came back before that
 */
public record ChatAnswer(
        String answer,
        boolean found,
        boolean grounded,
        List<Citation> citations,
        boolean llmCalled,
        String model,
        UsageInfo usage,
        RetrievalStats retrieval,
        long latencyMs,
        String answeredBy,
        Boolean truncated,
        List<String> suggestions
) {

    /**
     * Shown when the question is not about this repository, or the indexed code has nothing relevant to it
     * (answer-policy fix issue 1: the only two reasons left for a refusal).
     */
    public static final String NOT_FOUND_MESSAGE =
            "This question is not about this repository, or the indexed code has nothing on it. "
                    + "Ask about this repository's code, structure or configuration.";

    /** The model generated the answer. */
    public static final String BY_LLM = "llm";
    /** The pre-LLM not-found gate answered; no model call was made. */
    public static final String BY_NOT_FOUND_GATE = "not_found_gate";
    /** Part 10: served from the exact-wording answer cache (Redis); no embedding or model call. */
    public static final String BY_CACHE = "cache";
    /** Part 10: served from the semantic answer cache (pgvector); embedding only, no model call. */
    public static final String BY_SEMANTIC_CACHE = "semantic_cache";
    /** Part 10: a pure "where is X?" question answered from the symbol index; no embedding or model call. */
    public static final String BY_SYMBOL_INDEX = "symbol_index";

    public ChatAnswer {
        citations = citations == null ? List.of() : List.copyOf(citations);
        if (answeredBy == null || answeredBy.isBlank()) {
            answeredBy = llmCalled ? BY_LLM : BY_NOT_FOUND_GATE;
        }
        // a Boolean so JSON written before issue 7 (without the field) still reads; never null afterwards
        truncated = truncated != null && truncated;
        // Phase H: follow-up questions (at most 3); null in JSON written before Phase H
        suggestions = suggestions == null ? List.of()
                : List.copyOf(suggestions.subList(0, Math.min(MAX_SUGGESTIONS, suggestions.size())));
    }

    /** Phase H: at most this many follow-up suggestions. */
    public static final int MAX_SUGGESTIONS = 3;

    /** Without suggestions (answers that get none: not found, truncated, older callers). */
    public ChatAnswer(String answer, boolean found, boolean grounded, List<Citation> citations, boolean llmCalled,
                      String model, UsageInfo usage, RetrievalStats retrieval, long latencyMs, String answeredBy,
                      Boolean truncated) {
        this(answer, found, grounded, citations, llmCalled, model, usage, retrieval, latencyMs, answeredBy, truncated,
                List.of());
    }

    /** Pre-Part-10 shape: {@code answeredBy} follows from {@code llmCalled}. */
    public ChatAnswer(String answer, boolean found, boolean grounded, List<Citation> citations, boolean llmCalled,
                      String model, UsageInfo usage, RetrievalStats retrieval, long latencyMs) {
        this(answer, found, grounded, citations, llmCalled, model, usage, retrieval, latencyMs, null);
    }

    /** Without {@code truncated} (answers that were not cut short by the output limit). */
    public ChatAnswer(String answer, boolean found, boolean grounded, List<Citation> citations, boolean llmCalled,
                      String model, UsageInfo usage, RetrievalStats retrieval, long latencyMs, String answeredBy) {
        this(answer, found, grounded, citations, llmCalled, model, usage, retrieval, latencyMs, answeredBy, false);
    }
}
