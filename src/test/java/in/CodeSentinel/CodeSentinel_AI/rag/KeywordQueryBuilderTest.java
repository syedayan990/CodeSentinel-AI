
package in.CodeSentinel.CodeSentinel_AI.rag;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class KeywordQueryBuilderTest {

    private final KeywordQueryBuilder builder = new KeywordQueryBuilder();

    @Test
    void splitsCamelCaseAndUsesOrWithPrefix() {
        assertThat(builder.build("Where is refundOrder handled?"))
                .isEqualTo("refund:* | order:* | handled:*");
    }

    @Test
    void dropsHinglishAndEnglishStopWords() {
        assertThat(builder.build("Main class kya karti hai?"))
                .isEqualTo("main:*");
    }

    @Test
    void returnsNullWhenNoUsefulTerms() {
        assertThat(builder.build("kya hai?")).isNull();
    }

    @Test
    void neverEmitsTsquerySyntaxFromUserInput() {
        String q = builder.build("foo & bar | !baz :* ( ) ' \"");
        assertThat(q).matches("[a-z0-9:* |]+");
    }

    @Test
    void stopWordPartsOfIdentifiersAreKept() {
        // "repo"/"repository" are stop words, but here they are part of identifiers.
        String q = builder.build("How does requireIndexedRepo use RepoRepository?");

        assertThat(q).isEqualTo("require:* | indexed:* | repo:* | use | repository:*");
        assertThat(q).matches("[a-z0-9:* |]+");
    }

    @Test
    void standaloneStopWordsAreStillDropped() {
        assertThat(builder.build("what is the repo?")).isNull();
        assertThat(builder.build("Explain the method in this repo")).isNull();
    }

    @Test
    void snakeCaseAndDottedIdentifiersAreSplitLikeTheIndex() {
        assertThat(builder.build("Where is MAX_TERMS used by Foo.bar?"))
                .isEqualTo("max | terms:* | used:* | foo | bar");
    }
}
