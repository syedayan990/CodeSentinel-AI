
package io.github.syedayan990.codesentinel.rag.api;

public record RetrievalStats(
        int vectorHits,
        int keywordHits,
        int excerptsSent,
        Double bestDistance
) {
}
