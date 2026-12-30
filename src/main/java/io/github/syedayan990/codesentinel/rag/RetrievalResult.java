package io.github.syedayan990.codesentinel.rag;

import java.util.List;

/**
 * @param identifierHits chunks whose symbol name (or package path) exactly matched an
 *                       identifier named in the question
 * @param channels       the per-channel candidates before fusion, for development tracing only
 *                       ({@link RetrievalChannels#NONE} when not available); never part of an API response
 */
public record RetrievalResult(
        List<ScoredChunk> chunks,
        int vectorHits,
        int keywordHits,
        Double bestDistance,
        int identifierHits,
        RetrievalChannels channels
) {
    public RetrievalResult {
        if (channels == null) {
            channels = RetrievalChannels.NONE;
        }
    }

    public RetrievalResult(List<ScoredChunk> chunks, int vectorHits, int keywordHits, Double bestDistance,
                           int identifierHits) {
        this(chunks, vectorHits, keywordHits, bestDistance, identifierHits, RetrievalChannels.NONE);
    }

    public RetrievalResult(List<ScoredChunk> chunks, int vectorHits, int keywordHits, Double bestDistance) {
        this(chunks, vectorHits, keywordHits, bestDistance, 0);
    }
}
