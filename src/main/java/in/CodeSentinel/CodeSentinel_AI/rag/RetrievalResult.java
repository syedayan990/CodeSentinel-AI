package in.CodeSentinel.CodeSentinel_AI.rag;

import java.util.List;

/**
 * @param identifierHits chunks whose symbol name (or package path) exactly matched an
 *                       identifier named in the question
 */
public record RetrievalResult(
        List<ScoredChunk> chunks,
        int vectorHits,
        int keywordHits,
        Double bestDistance,
        int identifierHits
) {

    public RetrievalResult(List<ScoredChunk> chunks, int vectorHits, int keywordHits, Double bestDistance) {
        this(chunks, vectorHits, keywordHits, bestDistance, 0);
    }
}
