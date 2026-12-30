package io.github.syedayan990.codesentinel.rag;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 2: generic (project-agnostic) identifier detection in questions. */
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
}
