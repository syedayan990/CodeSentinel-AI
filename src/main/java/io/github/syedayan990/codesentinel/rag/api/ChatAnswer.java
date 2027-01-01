
package io.github.syedayan990.codesentinel.rag.api;

import java.util.List;

/**
 * The answer to one RAG question ({@code POST /api/chat}).
 *
 * @param answeredBy which route produced the answer: {@value #BY_LLM} (the model was called),
 *                   {@value #BY_NOT_FOUND_GATE} (the pre-LLM not-found gate), {@value #BY_CACHE} /
 *                   {@value #BY_SEMANTIC_CACHE} (answer cache), {@value #BY_SYMBOL_INDEX} (symbol index) or
 *                   {@value #BY_TECHNOLOGY_CHECK} (technology check); the last five make no model call. When not
 *                   given (null or blank, including the 9-argument constructor and JSON without the field) it
 *                   follows from {@code llmCalled}.
 * @param truncated  the model stopped at the output-token limit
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
     * (the only two reasons left for a refusal).
     */
    public static final String NOT_FOUND_MESSAGE =
            "This question is not about this repository, or the indexed code has nothing on it. "
                    + "Ask about this repository's code, structure or configuration.";

    /** The model generated the answer. */
    public static final String BY_LLM = "llm";
    /** The pre-LLM not-found gate answered; no model call was made. */
    public static final String BY_NOT_FOUND_GATE = "not_found_gate";
    /** Served from the exact-wording answer cache (Redis); no embedding or model call. */
    public static final String BY_CACHE = "cache";
    /** Served from the semantic answer cache (pgvector); embedding only, no model call. */
    public static final String BY_SEMANTIC_CACHE = "semantic_cache";
    /** A pure "where is X?" question answered from the symbol index; no embedding or model call. */
    public static final String BY_SYMBOL_INDEX = "symbol_index";
    /** "Does it use X?" when nothing in the index mentions X; no embedding or model call. */
    public static final String BY_TECHNOLOGY_CHECK = "technology_check";

    public ChatAnswer {
        citations = citations == null ? List.of() : List.copyOf(citations);
        if (answeredBy == null || answeredBy.isBlank()) {
            answeredBy = llmCalled ? BY_LLM : BY_NOT_FOUND_GATE;
        }
        // a Boolean so older cached JSON without the field still reads; never null afterwards
        truncated = truncated != null && truncated;
        // Follow-up questions (at most 3); null in older cached JSON
        suggestions = suggestions == null ? List.of()
                : List.copyOf(suggestions.subList(0, Math.min(MAX_SUGGESTIONS, suggestions.size())));
    }

    /** At most this many follow-up suggestions. */
    public static final int MAX_SUGGESTIONS = 3;

    /** Without suggestions (answers that get none: not found, truncated). */
    public ChatAnswer(String answer, boolean found, boolean grounded, List<Citation> citations, boolean llmCalled,
                      String model, UsageInfo usage, RetrievalStats retrieval, long latencyMs, String answeredBy,
                      Boolean truncated) {
        this(answer, found, grounded, citations, llmCalled, model, usage, retrieval, latencyMs, answeredBy, truncated,
                List.of());
    }

    /** Without a route: {@code answeredBy} follows from {@code llmCalled}. */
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
