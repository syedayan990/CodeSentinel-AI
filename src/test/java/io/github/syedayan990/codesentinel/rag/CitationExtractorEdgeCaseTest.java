package io.github.syedayan990.codesentinel.rag;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Edge cases complementing CitationExtractorTest (which covers ordering,
 * comma lists, hallucinated ids and no-citation answers).
 * A valid id only means the excerpt was supplied; it is not evidence that
 * the excerpt supports the claim.
 */
class CitationExtractorEdgeCaseTest {

    private final CitationExtractor extractor = new CitationExtractor();

    @Test
    void nullAnswerOrNonPositiveMaxIdYieldsNothing() {
        assertThat(extractor.extract(null, 5)).isEmpty();
        assertThat(extractor.extract("See [1]", 0)).isEmpty();
        assertThat(extractor.extract("See [1]", -3)).isEmpty();
    }

    @Test
    void maxIdBoundaryIsInclusive() {
        assertThat(extractor.extract("[3] [4]", 3)).containsExactly(3);
    }

    @Test
    void duplicatesAcrossFormatsCollapse() {
        assertThat(extractor.extract("[2] [2, 2] [2][1] [1,2]", 5)).containsExactly(2, 1);
    }

    @Test
    void whitespaceInsideCommaListsAndLeadingZerosAreAccepted() {
        assertThat(extractor.extract("[3 ,1 ,  2]", 5)).containsExactly(3, 1, 2);
        assertThat(extractor.extract("[01]", 5)).containsExactly(1);
    }

    @Test
    void mixedValidAndInvalidIdsInOneMarker() {
        assertThat(extractor.extract("[1, 9, 0, 2]", 3)).containsExactly(1, 2);
    }

    @Test
    void hugeNumbersAreIgnoredWithoutError() {
        assertThat(extractor.extract("[99999999999999999999] [1]", 3)).containsExactly(1);
    }

    @Test
    void unsupportedCitationFormatsAreNotRecognised() {
        // Documented behaviour: only [n] and [n, m] are supported.
        assertThat(extractor.extract("[^1] (1) [1-3] [Excerpt 1] 【1】 [ 1] [1,] {1}", 5)).isEmpty();
    }

    @Test
    void codeIndexingInAnswerIsNotACitation() {
        // Fixed (review M1): code such as args[1] is no longer read as citation 1,
        // whether inside backticks or attached to an identifier in prose.
        assertThat(extractor.extract("Use `args[1]` here.", 3)).isEmpty();
        assertThat(extractor.extract("Use args[1] here.", 3)).isEmpty();
    }
}
