package io.github.syedayan990.codesentinel.rag;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Generic (project-agnostic) identifier detection in questions. */
class QuestionIdentifiersTest {

    @Test
    void camelCaseMethodAndPascalCaseClassAreDetected() {
        QuestionIdentifiers ids = QuestionIdentifiers.parse("What does requireIndexedRepo do in PermissionFilter?");

        assertThat(ids.symbols()).containsExactly("requireIndexedRepo", "PermissionFilter");
        assertThat(ids.pathFragments()).isEmpty();
    }

    @Test
    void exactQualifiedMemberAndHashAndCallForms() {
        assertThat(QuestionIdentifiers.parse("Explain PermissionFilter.requireIndexedRepo").symbols())
                .containsExactly("PermissionFilter.requireIndexedRepo");
        assertThat(QuestionIdentifiers.parse("Explain PermissionFilter#requireIndexedRepo please").symbols())
                .containsExactly("PermissionFilter.requireIndexedRepo");
        assertThat(QuestionIdentifiers.parse("Where is validate() called?").symbols())
                .containsExactly("validate");
    }

    @Test
    void backtickedNamesAreTakenLiterallyEvenIfLowercase() {
        assertThat(QuestionIdentifiers.parse("How does `sync` work?").symbols()).containsExactly("sync");
    }

    @Test
    void snakeAndScreamingSnakeCase() {
        assertThat(QuestionIdentifiers.parse("Where is MAX_TERMS or max_scan_tuples used?").symbols())
                .containsExactly("MAX_TERMS", "max_scan_tuples");
    }

    @Test
    void fullyQualifiedClassGivesSymbolAndPackagePath() {
        QuestionIdentifiers ids = QuestionIdentifiers.parse("What is com.acme.billing.InvoiceService for?");

        assertThat(ids.symbols()).containsExactly("InvoiceService");
        assertThat(ids.pathFragments()).contains("/com/acme/billing/");
    }

    @Test
    void lowercasePackageNameBecomesPathFragmentOnly() {
        QuestionIdentifiers ids = QuestionIdentifiers.parse("What lives in the com.acme.billing package?");

        assertThat(ids.symbols()).isEmpty();
        assertThat(ids.pathFragments()).containsExactly("/com/acme/billing/");
    }

    @Test
    void mixedCasePackageNameIsAlsoTriedAsAWholePath() {
        QuestionIdentifiers ids = QuestionIdentifiers.parse("Explain in.Acme.Billing_Core.rag package");

        assertThat(ids.pathFragments()).contains("/in/acme/billing_core/rag/");
    }

    @Test
    void typeAndMemberPhrasesIncludingHinglish() {
        assertThat(QuestionIdentifiers.parse("Main class kya karti hai?").symbols()).containsExactly("Main");
        assertThat(QuestionIdentifiers.parse("What does the route method return?").symbols())
                .containsExactly("route");
        assertThat(QuestionIdentifiers.parse("The class handles login").symbols()).isEmpty();
    }

    @Test
    void ordinaryProseAbbreviationsAndVersionsAreNotIdentifiers() {
        QuestionIdentifiers ids = QuestionIdentifiers.parse(
                "How are refunds processed, e.g. for orders? Is Spring Boot 4.2 used? Kya ye secure hai?");

        assertThat(ids.isEmpty()).isTrue();
    }

    @Test
    void identifierCountIsCapped() {
        QuestionIdentifiers ids = QuestionIdentifiers.parse(
                "aA1 bB1 cC1 dD1 eE1 fF1 gG1 hH1 iI1 jJ1 kK1");

        assertThat(ids.symbols()).hasSize(QuestionIdentifiers.MAX_SYMBOLS);
    }

    @Test
    void nullAndBlankAreEmpty() {
        assertThat(QuestionIdentifiers.parse(null).isEmpty()).isTrue();
        assertThat(QuestionIdentifiers.parse("  ").isEmpty()).isTrue();
    }

    @Test
    void namesFromPythonGoAndScriptQuestionsAreFound() {
        assertThat(QuestionIdentifiers.parse("What does get_total return?").symbols()).containsExactly("get_total");
        assertThat(QuestionIdentifiers.parse("Where is Server.Route used?").symbols()).containsExactly("Server.Route");
        assertThat(QuestionIdentifiers.parse("Explain UserApi.getUser").symbols()).containsExactly("UserApi.getUser");
        assertThat(QuestionIdentifiers.parse("What is $store here?").symbols()).containsExactly("$store");
        assertThat(QuestionIdentifiers.parse("What does __init__ set up?").symbols()).containsExactly("__init__");
        assertThat(QuestionIdentifiers.parse("Why is _load private?").symbols()).containsExactly("_load");
        assertThat(QuestionIdentifiers.parse("How is the Server struct built?").symbols()).containsExactly("Server");
        assertThat(QuestionIdentifiers.parse("What does func main do?").symbols()).containsExactly("main");
        assertThat(QuestionIdentifiers.parse("Explain def load").symbols()).containsExactly("load");
    }

    @Test
    void aLowercaseModuleAndFunctionGivesTheFunctionAsWellAsThePath() {
        QuestionIdentifiers ids = QuestionIdentifiers.parse("What does cart.get_total return?");

        assertThat(ids.symbols()).containsExactly("cart.get_total", "get_total");
        assertThat(ids.pathFragments()).containsExactly("/cart/get_total/");
        assertThat(QuestionIdentifiers.parse("Is os.path.join used?").symbols()).isEmpty();
    }

    @Test
    void pricesAbbreviationsAndBareUnderscoresAreNotNames() {
        for (String q : List.of("Does it cost $5?", "Use it e.g. for tests", "What is _ here?")) {
            assertThat(QuestionIdentifiers.parse(q).symbols()).as(q).isEmpty();
        }
    }

    @Test
    void aTwoPartLowercaseMemberNameIsAlsoTriedWhole() {
        for (String member : List.of("res.send", "app.listen", "req.get")) {
            assertThat(QuestionIdentifiers.parse("What does " + member + " do with an object?").symbols())
                    .as(member).containsExactly(member);
        }
        assertThat(QuestionIdentifiers.parse("What lives in com.acme.billing?").symbols()).isEmpty();
        assertThat(QuestionIdentifiers.parse("Is os.path.join used?").symbols()).isEmpty();
        assertThat(QuestionIdentifiers.parse("What is in app.py and package.json?").symbols()).isEmpty();
    }
}
