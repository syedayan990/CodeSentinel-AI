
package io.github.syedayan990.codesentinel.rag;

public record ScoredChunk(
        RetrievedChunk chunk,
        double rrfScore,
        Double vectorDistance,
        Double keywordRank
) {
}
