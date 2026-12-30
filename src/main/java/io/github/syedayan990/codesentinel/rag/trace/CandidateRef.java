package io.github.syedayan990.codesentinel.rag.trace;

/**
 * Reference to a retrieved chunk by repository path and line range. Deliberately has no
 * field for source text and no database id. {@code rank} is 1-based; {@code score} is
 * nullable (the fused RRF score for ranked candidates).
 */
public record CandidateRef(String path, int startLine, int endLine, String symbol, int rank, Double score) {
    public CandidateRef {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("path is required");
        }
        if (rank < 1) {
            throw new IllegalArgumentException("rank is 1-based");
        }
    }
}
