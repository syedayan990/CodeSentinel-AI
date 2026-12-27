
package in.CodeSentinel.CodeSentinel_AI.rag;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CitationExtractorTest {

    private final CitationExtractor extractor = new CitationExtractor();

    @Test
    void extractsInOrderWithoutDuplicates() {
        assertThat(extractor.extract("A [2] then B [1][2] and C [3]", 6))
                .containsExactly(2, 1, 3);
    }

    @Test
    void supportsCommaLists() {
        assertThat(extractor.extract("See [1, 4]", 6))
                .containsExactly(1, 4);
    }

    @Test
    void dropsHallucinatedIds() {
        assertThat(extractor.extract("Fake [9] and [0] real [2]", 3))
                .containsExactly(2);
    }

    @Test
    void handlesNoCitations() {
        assertThat(extractor.extract("No refs here", 3))
                .isEmpty();
    }

    // ---- Phase H: Markdown answers ---------------------------------------------------------------

    @Test
    void citationsInsideTableCellsAreExtracted() {
        String table = "| Method | Path | Handler |\n|---|---|---|\n| GET | /orders | list [3] |\n| POST | /orders | place [1][4] |";
        assertThat(extractor.extract(table, 6)).containsExactly(3, 1, 4);
    }

    @Test
    void anAdjacentRunInAListItemYieldsEveryNumber() {
        assertThat(extractor.extract("- Gateway forwards to analytics [1][4][5].\n- Config [8][11][15]", 20))
                .containsExactly(1, 4, 5, 8, 11, 15);
    }

    @Test
    void headingsAndBoldLabelsWithoutMarkersYieldNothing() {
        assertThat(extractor.extract("### Purpose\n**Tech stack:**\n#### How to run", 6)).isEmpty();
    }
}
