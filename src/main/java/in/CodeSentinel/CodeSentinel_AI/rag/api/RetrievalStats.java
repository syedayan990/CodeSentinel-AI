
package in.CodeSentinel.CodeSentinel_AI.rag.api;

public record RetrievalStats(
        int vectorHits,
        int keywordHits,
        int excerptsSent,
        Double bestDistance
) {
}
