package io.github.syedayan990.codesentinel.rag;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** RAG properties are validated at binding time (startup), not per request. */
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
    void excerptSelectionDefaultsOnAndIsValidated() {
        RagProperties p = new RagProperties(40, 30, 12, 60, 0.8, 36000);
        assertThat(p.excerpts()).isEqualTo(RagProperties.Excerpts.DEFAULT);
        assertThat(p.excerpts().mergeOverlaps()).isTrue();
        assertThat(p.excerpts().maxPerFile()).isEqualTo(2);
        assertThat(p.excerpts().maxPerNamedFile()).isEqualTo(4);
        assertThat(new RagProperties(40, 30, 12, 60, 0.8, 36000, null, null).excerpts())
                .as("absent block binds to the default").isEqualTo(RagProperties.Excerpts.DEFAULT);
        assertThatCode(() -> new RagProperties.Excerpts(false, 0, 0)).doesNotThrowAnyException();
        assertThatThrownBy(() -> new RagProperties.Excerpts(true, -1, 4)).hasMessageContaining("app.rag.excerpts");
        assertThatThrownBy(() -> new RagProperties.Excerpts(true, 3, 2)).hasMessageContaining("max-per-named-file");
    }

    @Test
    void nonPositiveContextBudgetIsRejected() {
        assertThatThrownBy(() -> new RagProperties(20, 20, 6, 60, 0.8, 0)).hasMessageContaining("max-context-chars");
        assertThatThrownBy(() -> new RagProperties(20, 20, 6, 60, 0.8, -5)).hasMessageContaining("max-context-chars");
    }

    @Test
    void queryRewriteDefaultsLeaveRoomForLowReasoning() {
        RagProperties.QueryRewrite q = new RagProperties.QueryRewrite(null, null, null, null, null);
        assertThat(q.maxCompletionTokens()).isEqualTo(300);
        assertThat(q.timeout()).isEqualTo(java.time.Duration.ofSeconds(8));
    }

    @Test
    void phaseIOverviewBudgetAndDeepModelDefaults() {
        RagProperties p = new RagProperties(40, 30, 12, 60, 0.8, 36000);
        assertThat(p.overviewFinalTopK()).isEqualTo(16);
        assertThat(p.overviewMaxContextChars()).isEqualTo(48000);
        assertThat(p.finalTopKFor(false)).isEqualTo(12);
        assertThat(p.deepModelOrNull()).as("empty by default = the configured model").isNull();
        // never smaller than the ordinary settings
        RagProperties big = new RagProperties(40, 30, 20, 60, 0.8, 60000);
        assertThat(big.overviewFinalTopK()).isEqualTo(20);
        assertThat(big.overviewMaxContextChars()).isEqualTo(60000);
        RagProperties deep = new RagProperties(40, 30, 12, 60, 0.8, 36000, null, null, null, null, null, null, null,
                16, 48000, "  gpt-5.4 ");
        assertThat(deep.deepModelOrNull()).isEqualTo("gpt-5.4");
        assertThatThrownBy(() -> new RagProperties(40, 30, 12, 60, 0.8, 36000, null, null, null, null, null, null,
                null, 0, 48000, null)).hasMessageContaining("overview-final-top-k");
    }
}
