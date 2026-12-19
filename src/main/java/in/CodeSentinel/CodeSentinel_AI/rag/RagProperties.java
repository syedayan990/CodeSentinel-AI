package in.CodeSentinel.CodeSentinel_AI.rag;

import org.springframework.boot.context.properties.ConfigurationProperties;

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
        int maxContextChars
) {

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
    }

    private static void requirePositive(String name, int value) {
        if (value < 1) {
            throw new IllegalArgumentException(name + " must be at least 1.");
        }
    }
}
