
package in.CodeSentinel.CodeSentinel_AI.rag;

public record ScoredChunk(
        RetrievedChunk chunk,
        double rrfScore,
        Double vectorDistance,
        Double keywordRank
) {
}
