package in.CodeSentinel.CodeSentinel_AI.rag;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** L1: RAG properties are validated at binding time (startup), not per request. */
class RagPropertiesTest {

    @Test
    void validConfigurationIsAccepted() {
        assertThatCode(() -> new RagProperties(20, 20, 6, 60, 0.80, 24000)).doesNotThrowAnyException();
        assertThatCode(() -> new RagProperties(1, 1, 1, 0, 0.0, 1)).doesNotThrowAnyException();
        assertThatCode(() -> new RagProperties(1, 1, 1, 0, 2.0, 1)).doesNotThrowAnyException();
    }

    @Test
    void nonPositiveTopKValuesAreRejected() {
        assertThatThrownBy(() -> new RagProperties(0, 20, 6, 60, 0.8, 24000)).hasMessageContaining("vector-top-k");
        assertThatThrownBy(() -> new RagProperties(20, 0, 6, 60, 0.8, 24000)).hasMessageContaining("keyword-top-k");
        assertThatThrownBy(() -> new RagProperties(20, 20, 0, 60, 0.8, 24000)).hasMessageContaining("final-top-k");
        assertThatThrownBy(() -> new RagProperties(20, 20, -1, 60, 0.8, 24000)).hasMessageContaining("final-top-k");
    }

    @Test
    void negativeRrfKIsRejected() {
        assertThatThrownBy(() -> new RagProperties(20, 20, 6, -1, 0.8, 24000)).hasMessageContaining("rrf-k");
    }

    @Test
    void maxDistanceOutsideCosineRangeIsRejected() {
        assertThatThrownBy(() -> new RagProperties(20, 20, 6, 60, -0.1, 24000)).hasMessageContaining("max-distance");
        assertThatThrownBy(() -> new RagProperties(20, 20, 6, 60, 2.01, 24000)).hasMessageContaining("max-distance");
        assertThatThrownBy(() -> new RagProperties(20, 20, 6, 60, Double.NaN, 24000)).hasMessageContaining("max-distance");
    }

    @Test
    void nonPositiveContextBudgetIsRejected() {
        assertThatThrownBy(() -> new RagProperties(20, 20, 6, 60, 0.8, 0)).hasMessageContaining("max-context-chars");
        assertThatThrownBy(() -> new RagProperties(20, 20, 6, 60, 0.8, -5)).hasMessageContaining("max-context-chars");
    }
}
