
package in.CodeSentinel.CodeSentinel_AI.rag;

import java.util.List;

public record RetrievalResult(
        List<ScoredChunk> chunks,
        int vectorHits,
        int keywordHits,
        Double bestDistance
) {
}
