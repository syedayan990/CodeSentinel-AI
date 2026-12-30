package io.github.syedayan990.codesentinel.rag.api;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Citation.of URL generation. A well-formed citation only proves the link
 * points at the excerpt that was sent; it does not prove the excerpt
 * supports the answer's claims.
 */
class CitationTest {

    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";

    @Test
    void buildsCommitPinnedGitHubUrlWithLineRangeAndSymbol() {
        Citation c = Citation.of(3, "octo/shop", SHA, "src/main/java/Refund.java", 12, 48, "Refund.apply");

        assertThat(c.id()).isEqualTo(3);
        assertThat(c.filePath()).isEqualTo("src/main/java/Refund.java");
        assertThat(c.startLine()).isEqualTo(12);
        assertThat(c.endLine()).isEqualTo(48);
        assertThat(c.symbol()).isEqualTo("Refund.apply");
        assertThat(c.url()).isEqualTo(
                "https://github.com/octo/shop/blob/" + SHA + "/src/main/java/Refund.java#L12-L48");
        // Pinned to the commit SHA, never to a branch name.
        assertThat(c.url()).doesNotContain("/blob/main/");
    }

    @Test
    void encodesSpacesAsPercent20NotPlus() {
        Citation c = Citation.of(1, "octo/shop", SHA, "docs/My File.java", 1, 2, null);

        assertThat(c.url()).contains("/docs/My%20File.java#L1-L2").doesNotContain("+");
        assertThat(c.filePath()).isEqualTo("docs/My File.java");   // display path unchanged
        assertThat(c.symbol()).isNull();
    }

    @Test
    void encodesUrlSignificantCharactersPerSegmentAndKeepsSlashes() {
        Citation c = Citation.of(1, "octo/shop", SHA, "src/a#b?c%d+e&f.java", 5, 5, null);

        assertThat(c.url()).endsWith("/src/a%23b%3Fc%25d%2Be%26f.java#L5-L5");
        // Exactly one '#' (the line fragment) and no raw '?'.
        assertThat(c.url().chars().filter(ch -> ch == '#').count()).isEqualTo(1);
        assertThat(c.url()).doesNotContain("?");
    }

    @Test
    void encodesNonAsciiAsUtf8() {
        Citation c = Citation.of(1, "octo/shop", SHA, "src/ünï/日本.java", 1, 3, null);

        assertThat(c.url()).contains("/src/%C3%BCn%C3%AF/%E6%97%A5%E6%9C%AC.java#L1-L3");
    }

    @Test
    void cannotInjectExtraPathSegmentsOrSchemesThroughFilePath() {
        Citation c = Citation.of(1, "octo/shop", SHA, "javascript:alert(1)\\..", 1, 1, null);

        assertThat(c.url()).startsWith("https://github.com/octo/shop/blob/" + SHA + "/");
        assertThat(c.url()).contains("javascript%3Aalert%281%29%5C..");
    }
}
