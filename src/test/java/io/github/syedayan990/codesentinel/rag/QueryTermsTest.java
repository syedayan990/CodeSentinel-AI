package io.github.syedayan990.codesentinel.rag;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Word classes used by the not-found gate. Pure: no database. */
class QueryTermsTest {

    private static List<String> content(String q) {
        return QueryTerms.of(q).contentWords().stream().map(QueryTerms.ContentWord::tsQuery).toList();
    }

    private static List<List<String>> literals(String q) {
        return QueryTerms.of(q).literals().stream().map(QueryTerms.Literal::parts).toList();
    }

    @Test
    void stopAndGenericWordsNeverBecomeContentWordsOrLiterals() {
        for (String w : List.of("service", "model", "product", "into", "files", "multiple", "how", "the",
                "request", "data", "api", "implemented", "whether", "using")) {
            assertThat(QueryTerms.isStopOrGeneric(w)).as(w).isTrue();
        }
        assertThat(content("How does the payment service refund a credit card charge?"))
                .containsExactly("payment:*", "refund:*", "credit:*", "card", "charge:*");
        assertThat(content("Which machine learning model ranks product recommendations?"))
                .containsExactly("machine:*", "learn:*", "ranks", "recommendation:*");
        assertThat(content("How are video files transcoded into multiple resolutions?"))
                .containsExactly("video", "transcod:*", "resolution:*");
    }

    @Test
    void literalShapesAreRecognisedAndSplitLikeTheIndex() {
        assertThat(literals("Where is IDEMPOTENCY_MISMATCH thrown?")).containsExactly(List.of("idempotency", "mismatch"));
        assertThat(literals("Which code reads gateway.cache.max-body-bytes?"))
                .containsExactly(List.of("gateway", "cache", "max", "body", "bytes"));
        assertThat(literals("Is X-Should-Retry honoured?")).containsExactly(List.of("should", "retry"));
        assertThat(literals("Where is BLMOVE used?")).containsExactly(List.of("blmove"));
        assertThat(literals("Is IPv6 supported?")).containsExactly(List.of("ipv6"));
        assertThat(literals("Where is `traceparent` built?")).containsExactly(List.of("traceparent"));
        assertThat(literals("What does \"max stored body bytes\" limit?"))
                .containsExactly(List.of("max", "stored", "body", "bytes"));
        assertThat(literals("What does maxStoredBodyBytes limit?")).containsExactly(List.of("max", "stored", "body", "bytes"));
    }

    @Test
    void literalsMadeOnlyOfStopOrGenericWordsAreNotLiterals() {
        assertThat(literals("What does `service` do?")).isEmpty();
        assertThat(literals("How does the API work?")).isEmpty();
        assertThat(literals("What is `the-data`?")).isEmpty();
    }

    @Test
    void literalAndIdentifierTokensAreNotCountedAgainAsContentWords() {
        QueryTerms t = QueryTerms.of("Where is IDEMPOTENCY_MISMATCH thrown by IdempotencyService.begin?");
        assertThat(t.contentWords()).extracting(QueryTerms.ContentWord::word).containsExactly("thrown");
        assertThat(t.literals()).extracting(QueryTerms.Literal::parts)
                .containsExactly(List.of("idempotency", "mismatch"), List.of("idempotency", "service", "begin"));
    }

    @Test
    void normalisationStripsOneSuffixOnlyWhenAFiveLetterStemRemains() {
        assertThat(QueryTerms.normalise("card").tsQuery()).isEqualTo("card");                // < 6: exact
        assertThat(QueryTerms.normalise("ranks").tsQuery()).isEqualTo("ranks");              // < 6: exact
        assertThat(QueryTerms.normalise("masked").tsQuery()).isEqualTo("masked:*");          // "mask" too short
        assertThat(QueryTerms.normalise("logging").tsQuery()).isEqualTo("logging:*");        // "logg" too short
        assertThat(QueryTerms.normalise("refunds").tsQuery()).isEqualTo("refund:*");
        assertThat(QueryTerms.normalise("learning").tsQuery()).isEqualTo("learn:*");
        assertThat(QueryTerms.normalise("messages").tsQuery()).isEqualTo("messag:*");        // "es" before "s"
        assertThat(QueryTerms.normalise("reconciled").tsQuery()).isEqualTo("reconcil:*");
    }

    @Test
    void contentWordsAreDeduplicatedAfterNormalisation() {
        assertThat(content("refunds refund refunding Refunds")).containsExactly("refund:*");
    }

    @Test
    void emptyOrBlankQuestionHasNoTerms() {
        assertThat(QueryTerms.of(null).literals()).isEmpty();
        assertThat(QueryTerms.of("   ").contentWords()).isEmpty();
    }

    @Test
    void tsQueryTermsContainOnlySafeCharacters() {
        QueryTerms t = QueryTerms.of("Why does `a'b|c&d!(e)` and 'quoted:*' fail? x:y z--w");
        t.literals().forEach(l -> assertThat(l.tsQuery()).matches("[a-z0-9]+( & [a-z0-9]+)*"));
        t.contentWords().forEach(w -> assertThat(w.tsQuery()).matches("[a-z]+(:\\*)?"));
    }

    @Test
    void namesFromEveryIndexedLanguageBecomeLiteralsAndStopWordsAreDropped() {
        String q = "how is get_total computed in Server.Route for UserApi.getUser and $store";
        QueryTerms t = QueryTerms.of(q);

        // user, api and get are all generic, so that literal says nothing to the gate; the name is still looked up
        assertThat(t.literals()).extracting(QueryTerms.Literal::text).containsExactly("get_total", "Server.Route");
        assertThat(QuestionIdentifiers.parse(q).symbols())
                .containsExactly("get_total", "Server.Route", "UserApi.getUser", "$store");
        assertThat(t.contentWords()).extracting(QueryTerms.ContentWord::word).containsExactly("comput", "store");
    }
}
