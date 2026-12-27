
package in.CodeSentinel.CodeSentinel_AI.rag;

import org.junit.jupiter.api.Test;

import java.util.List;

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
    void hinglishFunctionWordsAreStopWords() {
        // answer-policy fix issue 9: only the content words reach the keyword query
        assertThat(builder.build("kaunsa database use hota hai?")).isEqualTo("database:* | use");
        assertThat(builder.build("ye login kaise kaam karta hai, isko bhi samjhao")).isEqualTo("login:* | kaam:*");
        assertThat(builder.build("owner ka data kahan save hota hai par")).isEqualTo("owner:* | data:* | save:*");
        assertThat(builder.build("kya ye ho sakta hai? sirf batao, dikhao bhi")).isEqualTo("sakta:*");
        for (String w : List.of("kaisa", "kyu", "kaha", "kaunsa", "kaunsi", "ho", "mai", "par", "pe", "isko", "usko",
                "bata", "samjha", "dikhao", "bhi", "sirf", "kya", "hai", "kaise", "karta", "ka", "ki", "ke", "me",
                "mein", "se", "ye", "wo", "is", "us", "batao", "samjhao", "explain", "aur", "ya")) {
            assertThat(KeywordQueryBuilder.STOP_WORDS).as(w).contains(w);
        }
    }

    @Test
    void hinglishStopWordsInsideIdentifiersAreKept() {
        // "par" and "pe" are stop words, but as parts of a code identifier they stay (the index splits them so)
        assertThat(builder.build("parSer kahan hai")).isEqualTo("par | ser");
    }

    @Test
    void snakeCaseAndDottedIdentifiersAreSplitLikeTheIndex() {
        assertThat(builder.build("Where is MAX_TERMS used by Foo.bar?"))
                .isEqualTo("max | terms:* | used:* | foo | bar");
    }
}
