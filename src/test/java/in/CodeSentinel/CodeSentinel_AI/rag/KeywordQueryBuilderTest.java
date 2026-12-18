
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
}
