
package in.CodeSentinel.CodeSentinel_AI.indexing.chunking;

public record EmbeddedChunk(
        CodeChunk chunk,
        String contentHash,
        float[] embedding
) {
}
