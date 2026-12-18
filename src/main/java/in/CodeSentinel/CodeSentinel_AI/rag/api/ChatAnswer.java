
package in.CodeSentinel.CodeSentinel_AI.rag.api;

import java.util.List;

public record ChatAnswer(
        String answer,
        boolean found,
        boolean grounded,
        List<Citation> citations,
        boolean llmCalled,
        String model,
        UsageInfo usage,
        RetrievalStats retrieval,
        long latencyMs
) {

    public static final String NOT_FOUND_MESSAGE =
            "I couldn't find this in the indexed code of this repository.";

    public ChatAnswer {
        citations = citations == null ? List.of() : List.copyOf(citations);
    }
}
