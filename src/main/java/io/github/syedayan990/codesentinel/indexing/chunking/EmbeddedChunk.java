
package io.github.syedayan990.codesentinel.indexing.chunking;

public record EmbeddedChunk(
        CodeChunk chunk,
        String contentHash,
        float[] embedding
) {
}
