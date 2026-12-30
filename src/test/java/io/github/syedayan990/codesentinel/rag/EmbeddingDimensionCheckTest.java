package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.indexing.ChunkEmbedder;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** L2: one embedding-size constant, checked against configuration at startup. */
class EmbeddingDimensionCheckTest {

    @Test
    void matchingOrUnsetDimensionsAreAccepted() {
        assertThatCode(() -> new EmbeddingDimensionCheck(ChunkEmbedder.DIMENSIONS)).doesNotThrowAnyException();
        assertThatCode(() -> new EmbeddingDimensionCheck(null)).doesNotThrowAnyException();
    }

    @Test
    void mismatchedConfiguredDimensionsFailStartup() {
        assertThatThrownBy(() -> new EmbeddingDimensionCheck(3072))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("3072")
                .hasMessageContaining(String.valueOf(ChunkEmbedder.DIMENSIONS));
    }

    @Test
    void retrieverUsesTheSameConstantAsTheIndexer() {
        HybridRetriever retriever = new HybridRetriever(null, new KeywordQueryBuilder(), RagTestFixtures.props(24000));
        float[] wrong = new float[ChunkEmbedder.DIMENSIONS + 1];
        Arrays.fill(wrong, 0.1f);

        assertThatThrownBy(() -> retriever.retrieve(1L, 1L, "q", wrong))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(String.valueOf(ChunkEmbedder.DIMENSIONS));
    }
}
