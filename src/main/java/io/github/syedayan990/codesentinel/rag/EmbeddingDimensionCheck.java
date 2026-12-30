package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.indexing.ChunkEmbedder;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Fails application startup if the configured embedding size differs from the size
 * the schema and code use ({@link ChunkEmbedder#DIMENSIONS}, {@code vector(1536)} in V3).
 * Without this, a changed {@code spring.ai.openai.embedding.dimensions} would only
 * surface as a failure on every indexing job and every chat request.
 */
@Component
public class EmbeddingDimensionCheck {

    public EmbeddingDimensionCheck(
            @Value("${spring.ai.openai.embedding.dimensions:#{null}}") Integer configured
    ) {
        verify(configured);
    }

    static void verify(Integer configured) {
        if (configured != null && configured != ChunkEmbedder.DIMENSIONS) {
            throw new IllegalStateException(
                    "spring.ai.openai.embedding.dimensions=" + configured
                            + " does not match the stored embedding size " + ChunkEmbedder.DIMENSIONS
                            + " (code_chunks.embedding vector(" + ChunkEmbedder.DIMENSIONS + "))."
            );
        }
    }
}
