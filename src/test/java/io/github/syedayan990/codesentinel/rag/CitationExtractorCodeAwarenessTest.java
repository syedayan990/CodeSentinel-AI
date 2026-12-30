package io.github.syedayan990.codesentinel.rag;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regression tests for review finding M1: array indexes and code must not be
 * treated as citation markers, and code must never be altered by cleanup.
 */
class CitationExtractorCodeAwarenessTest {

    private final CitationExtractor extractor = new CitationExtractor();

    // ---- array indexes / subscripts -------------------------------------------------

    @Test
    void arrayIndexesInProseAreNotCitations() {
        String answer = "It reads arr[0], then args[1] and items[2].";

        assertThat(extractor.extract(answer, 3)).isEmpty();
        assertThat(extractor.sanitize(answer, 3)).isEqualTo(answer);
    }

    @Test
    void outOfRangeArrayIndexesAreNotStrippedFromProse() {
        String answer = "The buffer uses buf[7] and matrix_2[99].";

        assertThat(extractor.sanitize(answer, 2)).isEqualTo(answer);
    }

    @Test
    void callResultAndChainedSubscriptsAreNotCitations() {
        String answer = "Use foo()[1], grid[0][2] and map.get(k)[1] carefully.";

        assertThat(extractor.extract(answer, 3)).isEmpty();
        assertThat(extractor.sanitize(answer, 3)).isEqualTo(answer);
    }

    @Test
    void unicodeIdentifierSubscriptIsNotACitation() {
        assertThat(extractor.extract("Value of größe[1] is used.", 3)).isEmpty();
    }

    // ---- inline code -----------------------------------------------------------------

    @Test
    void inlineCodeIsNeverParsedOrChanged() {
        String answer = "Call `args[1]` and `x[9]` and `[2]` here [1].";

        assertThat(extractor.extract(answer, 3)).containsExactly(1);
        assertThat(extractor.sanitize(answer, 3)).isEqualTo(answer);
    }

    @Test
    void citationRightAfterInlineCodeIsStillACitation() {
        String answer = "Handled in `RagService`[2] and `Refund.apply` [1].";

        assertThat(extractor.extract(answer, 2)).containsExactly(2, 1);
    }

    // ---- fenced code -----------------------------------------------------------------

    @Test
    void fencedCodeIsNeverParsedOrChangedIncludingWhitespace() {
        String code = """
                ```java
                int first = arr[0];
                    return   values[7]   +   items[1];   // [3]
                ```""";
        String answer = "Here is the code [2]:\n" + code + "\nSee also [9].";

        assertThat(extractor.extract(answer, 3)).containsExactly(2);
        assertThat(extractor.sanitize(answer, 3))
                .isEqualTo("Here is the code [2]:\n" + code + "\nSee also .");
    }

    @Test
    void tildeFencedCodeIsProtected() {
        String answer = "Look [1]\n~~~\nx = a[2]  [3]\n~~~";

        assertThat(extractor.extract(answer, 3)).containsExactly(1);
        assertThat(extractor.sanitize(answer, 3)).isEqualTo(answer);
    }

    @Test
    void unterminatedFenceIsTreatedAsCodeToTheEnd() {
        String answer = "Snippet [1]:\n```\nreturn list[2]; // [3] [9]";

        assertThat(extractor.extract(answer, 3)).containsExactly(1);
        assertThat(extractor.sanitize(answer, 3)).isEqualTo(answer);
    }

    // ---- L5: CommonMark code spans and fences ------------------------------------------

    @Test
    void fourBacktickFenceContainingATripleFenceIsOneCodeBlock() {
        String answer = "Example [1]:\n````md\n```\ninner [2] and [9]\n```\n````\nOutside [3].";

        assertThat(extractor.extract(answer, 3)).containsExactly(1, 3);
        assertThat(extractor.sanitize(answer, 3)).isEqualTo(answer);
    }

    @Test
    void doubleBacktickInlineSpanWithABacktickInsideIsCode() {
        String answer = "Use ``a`b [2]`` then [1].";

        assertThat(extractor.extract(answer, 3)).containsExactly(1);
        assertThat(extractor.sanitize(answer, 3)).isEqualTo(answer);
    }

    @Test
    void indentedFenceUpToThreeSpacesIsRecognised() {
        String answer = "See [1]\n   ```\n   x = a[2] [3]\n   ```\nDone.";

        assertThat(extractor.extract(answer, 3)).containsExactly(1);
    }

    @Test
    void closingFenceMustUseTheSameCharacter() {
        // A ~~~ line does not close a ``` fence, so everything after stays code.
        String answer = "A [1]\n```\ncode [2]\n~~~\nstill code [3]";

        assertThat(extractor.extract(answer, 3)).containsExactly(1);
    }

    @Test
    void allCitedIdsIncludesOutOfRangeNumbersButIgnoresCode() {
        assertThat(extractor.allCitedIds("Real [1] and missing [7]; code `x[9]` and arr[4].")).containsExactly(1, 7);
        assertThat(extractor.allCitedIds(null)).isEmpty();
    }

    // ---- legitimate citations still work ----------------------------------------------

    @Test
    void singleAndGroupedCitationsAreExtracted() {
        assertThat(extractor.extract("Refunds are applied [1].", 2)).containsExactly(1);
        assertThat(extractor.extract("Both files matter [1, 2].", 2)).containsExactly(1, 2);
        assertThat(extractor.extract("Adjacent markers [1][2].", 2)).containsExactly(1, 2);
        assertThat(extractor.extract("(see [2]) and, [1].", 2)).containsExactly(2, 1);
    }

    @Test
    void validCitationsAreKeptAndInvalidIdsDropped() {
        assertThat(extractor.sanitize("Both [1, 2].", 2)).isEqualTo("Both [1, 2].");
        assertThat(extractor.sanitize("Mixed [2, 9].", 2)).isEqualTo("Mixed [2].");
        assertThat(extractor.sanitize("Run [1][7][2].", 2)).isEqualTo("Run [1][2].");
    }

    @Test
    void invalidOnlyMarkersAreRemovedWithExistingSpacingBehaviour() {
        assertThat(extractor.sanitize("Made up [7].", 2)).isEqualTo("Made up .");
        assertThat(extractor.sanitize("It is in [5] and [3, 4].", 2)).isEqualTo("It is in and .");
    }

    @Test
    void nullAndEmptyInputsAreSafe() {
        assertThat(extractor.extract(null, 3)).isEmpty();
        assertThat(extractor.extract("[1]", 0)).isEmpty();
        assertThat(extractor.sanitize(null, 3)).isNull();
        assertThat(extractor.sanitize("", 3)).isEmpty();
    }
}
