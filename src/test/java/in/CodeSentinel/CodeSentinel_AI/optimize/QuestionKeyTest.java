package in.CodeSentinel.CodeSentinel_AI.optimize;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Part 10 Phase 1: {@link QuestionKey} is deterministic, normalizes as documented, and never exposes the question. */
class QuestionKeyTest {

    private static final String HEX64 = "^[0-9a-f]{64}$";

    // ------------------------------------------------------------------ exact hash

    @Test
    void theExactHashIsTheSha256OfTheNormalizedQuestion() {
        // SHA-256("abc"), the FIPS 180-2 test vector: "ABC?" normalizes to "abc"
        assertThat(QuestionKey.exactHash("ABC?"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assertThat(QuestionKey.exactHash("Where is UserService?")).matches(HEX64)
                .isEqualTo(QuestionKey.exactHash("Where is UserService?"));      // deterministic
    }

    @Test
    void caseWhitespaceAndEdgePunctuationDoNotChangeTheExactKey() {
        String key = QuestionKey.exactHash("UserService kahan hai");
        for (String variant : List.of("UserService kahan hai?", "userservice  kahan hai", "  USERSERVICE\tkahan\nhai!! ",
                "\"UserService kahan hai\"", "`UserService kahan hai`.", "UserService kahan hai???")) {
            assertThat(QuestionKey.exactHash(variant)).as(variant).isEqualTo(key);
        }
        // Unicode compatibility forms (NFKC): full-width letters are the same question
        assertThat(QuestionKey.exactHash("ＵｓｅｒＳｅｒｖｉｃｅ kahan hai")).isEqualTo(key);
    }

    @Test
    void differentWordingInsideTheQuestionIsADifferentExactKey() {
        String key = QuestionKey.exactHash("where is UserService");
        assertThat(QuestionKey.exactHash("where is UserServices")).isNotEqualTo(key);
        assertThat(QuestionKey.exactHash("where is User Service")).isNotEqualTo(key);
        assertThat(QuestionKey.exactHash("where is UserService.save")).isNotEqualTo(key);
        // only trailing punctuation is dropped, inner punctuation stays
        assertThat(QuestionKey.exactHash("where? is UserService")).isNotEqualTo(key);
    }

    @Test
    void nullBlankAndPunctuationOnlyQuestionsHaveNoKeyAndTheErrorNeverEchoesTheInput() {
        for (String q : Arrays.asList(null, "", "   ", "\t\n", "???", "\"\"", " `?!. ")) {
            assertThatThrownBy(() -> QuestionKey.exactHash(q)).as(String.valueOf(q))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> QuestionKey.guardHash(q)).as(String.valueOf(q))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> QuestionKey.exactHash("???"))
                .hasMessage("A question key needs a non-blank question.");
        assertThat(QuestionKey.guardTokens(null)).isEmpty();
        assertThat(QuestionKey.normalize(null)).isEmpty();
    }

    // ------------------------------------------------------------------ guard hash

    @Test
    void paraphrasesShareTheGuardWhilePolarityNumbersAndIdentifiersDoNot() {
        assertThat(QuestionKey.guardHash("Where is OwnerController defined?"))
                .isEqualTo(QuestionKey.guardHash("which file has OwnerController"))
                .matches(HEX64);
        assertThat(QuestionKey.guardHash("max length of a pet name"))
                .isNotEqualTo(QuestionKey.guardHash("min length of a pet name"));
        assertThat(QuestionKey.guardHash("what happens after 3 retries"))
                .isNotEqualTo(QuestionKey.guardHash("what happens after 5 retries"));
        assertThat(QuestionKey.guardHash("Where is OwnerController?"))
                .isNotEqualTo(QuestionKey.guardHash("Where is VetController?"));
        assertThat(QuestionKey.guardHash("is a blank name allowed"))
                .isNotEqualTo(QuestionKey.guardHash("is a blank name not allowed"));
        assertThat(QuestionKey.guardHash("how is a visit saved"))
                .isNotEqualTo(QuestionKey.guardHash("how is a visit deleted"));
    }

    @Test
    void guardTokensUseBaseFormsAndAreOrderAndCaseIndependent() {
        assertThat(QuestionKey.guardTokens("Which validation ALLOWS a blank name? max 30"))
                .isEqualTo(QuestionKey.guardTokens("max 30: is a blank name allowed, which validation"))
                .contains("w:allow", "w:max", "n:30");
        assertThat(QuestionKey.guardTokens("what does savePet do when validation fails"))
                .contains("id:savepet", "w:fail");
        assertThat(QuestionKey.guardTokens("where is the controller")).isEmpty();   // no guard words at all
    }

    @Test
    void nothingThatLeavesTheClassContainsTheQuestionText() {
        String question = "Where is SecretProjectZeta handled after 42 failures?";
        assertThat(QuestionKey.exactHash(question)).matches(HEX64).doesNotContainIgnoringCase("zeta");
        assertThat(QuestionKey.guardHash(question)).matches(HEX64).doesNotContainIgnoringCase("zeta");
        Set<String> tokens = QuestionKey.guardTokens(question);
        assertThat(String.join(" ", tokens)).doesNotContain("handled").doesNotContain("where")
                .doesNotContain(question.toLowerCase());
        assertThat(tokens).allMatch(t -> t.startsWith("id:") || t.startsWith("n:") || t.startsWith("w:")
                || t.startsWith("r:") || t.startsWith("rel:") || t.startsWith("dir:"));
    }

    // ------------------------------------------------------------------ Part 10: false-hit protection

    @Test
    void callerAndCalleeDirectionAreDifferentGuards() {
        assertThat(QuestionKey.guardHash("who calls OwnerController.processFindForm"))
                .isNotEqualTo(QuestionKey.guardHash("what does OwnerController.processFindForm call"));
        assertThat(QuestionKey.guardHash("which methods call OwnerController.processFindForm"))
                .isEqualTo(QuestionKey.guardHash("who calls OwnerController.processFindForm"));
        assertThat(QuestionKey.guardHash("OwnerController.processFindForm is called by which methods"))
                .isNotEqualTo(QuestionKey.guardHash("who calls OwnerController.processFindForm"));
        assertThat(QuestionKey.guardHash("who are the callers of PetValidator"))
                .isNotEqualTo(QuestionKey.guardHash("who are the callees of PetValidator"));
        assertThat(QuestionKey.guardHash("does OwnerService extend BaseService"))
                .isNotEqualTo(QuestionKey.guardHash("does BaseService extend OwnerService"));
        assertThat(QuestionKey.guardHash("convert OwnerDto to Owner"))
                .isNotEqualTo(QuestionKey.guardHash("convert Owner to OwnerDto"));
    }

    @Test
    void rolesNumbersIdentifiersMinMaxAndNegationAreDifferentGuards() {
        assertThat(QuestionKey.guardHash("can an admin delete a VisitRecord"))
                .isNotEqualTo(QuestionKey.guardHash("can a user delete a VisitRecord"));
        assertThat(QuestionKey.guardHash("can an admin delete a VisitRecord"))
                .isEqualTo(QuestionKey.guardHash("can an administrator delete a VisitRecord"));
        assertThat(QuestionKey.guardHash("what does PetValidator return for 3 errors"))
                .isNotEqualTo(QuestionKey.guardHash("what does PetValidator return for 30 errors"));
        assertThat(QuestionKey.guardHash("minimum length in PetValidator"))
                .isNotEqualTo(QuestionKey.guardHash("maximum length in PetValidator"));
        assertThat(QuestionKey.guardHash("is PetValidator applied to every Pet"))
                .isNotEqualTo(QuestionKey.guardHash("is PetValidator not applied to every Pet"));
        assertThat(QuestionKey.guardHash("all owners except OwnerA"))
                .isNotEqualTo(QuestionKey.guardHash("all owners OwnerA"));
    }

    @Test
    void onlyQuestionsNamingAnIdentifierMayMatchByMeaning() {
        assertThat(QuestionKey.semanticEligible("how does OwnerController.processFindForm work")).isTrue();
        assertThat(QuestionKey.semanticEligible("how does login work")).isFalse();
        assertThat(QuestionKey.semanticEligible("how does logout work")).isFalse();
        assertThat(QuestionKey.semanticEligible(null)).isFalse();
        assertThat(QuestionKey.semanticEligible("  ")).isFalse();
    }

    // ------------------------------------------------------------------ Part 10: one anchor, free qualifiers

    private static final String Q1 = "What is the maximum length of a pet name according to PetValidator?";
    private static final String Q2 = "According to PetValidator, how long can a pet name be at most?";

    private static void assertDifferentGuards(String a, String b) {
        assertThat(QuestionKey.guardHash(a)).as(a + "  <->  " + b).isNotEqualTo(QuestionKey.guardHash(b));
    }

    @Test
    void aReorderedParaphraseWithOneIdentifierAndOnlyFreeQualifiersSharesTheGuard() {
        assertThat(QuestionKey.guardHash(Q1)).isEqualTo(QuestionKey.guardHash(Q2)).matches(HEX64);
        assertThat(QuestionKey.guardTokens(Q1)).containsExactly("id:petvalidator", "w:max");
        assertThat(QuestionKey.guardTokens(Q2)).containsExactly("id:petvalidator", "w:max");
        assertThat(QuestionKey.guardHash("What is the maximum length of a pet name in PetValidator?"))
                .isEqualTo(QuestionKey.guardHash("In PetValidator, how long can a pet name be at most?"));
        assertThat(QuestionKey.guardHash("Is any field optional in PetValidator?"))
                .isEqualTo(QuestionKey.guardHash("In PetValidator, is any field optional?"));
    }

    @Test
    void accordingToIsNotADirectionButARealToStillIs() {
        assertThat(QuestionKey.guardTokens(Q1)).doesNotContain("dir:to");
        assertThat(QuestionKey.guardSequence(Q2)).doesNotContain("dir:to");
        assertThat(QuestionKey.guardTokens("convert OwnerDto to Owner")).contains("dir:to");
        assertThat(QuestionKey.guardTokens("is PetValidator applied to every Pet")).contains("dir:to");
        // genuine FROM / TO direction stays order-sensitive
        assertDifferentGuards("convert OwnerDto to Owner", "convert Owner to OwnerDto");
        assertDifferentGuards("what is sent from PetValidator", "what is sent to PetValidator");
        assertDifferentGuards("data flowing from PetController to PetValidator",
                "data flowing from PetValidator to PetController");
        // a different identifier after "according to" is still a different guard
        assertDifferentGuards(Q1, "What is the maximum length of a pet name according to OwnerValidator?");
        // the exact key is untouched: "according to" is still part of the question there
        assertThat(QuestionKey.exactHash(Q1)).isNotEqualTo(QuestionKey.exactHash(
                "What is the maximum length of a pet name PetValidator?"));
    }

    @Test
    void maximumMinimumNegationAndScopeStayApartWhenTheAnchorFloats() {
        assertDifferentGuards(Q1, "What is the minimum length of a pet name according to PetValidator?");
        assertDifferentGuards(Q2, "According to PetValidator, how short can a pet name be at least?");
        assertDifferentGuards("is the max length checked before the min length in PetValidator",
                "is the min length checked before the max length in PetValidator");
        assertDifferentGuards("PetValidator with 3 errors and 30 warnings", "PetValidator with 30 errors and 3 warnings");
        assertDifferentGuards("does PetValidator reject names that are not empty",
                "does PetValidator not reject names that are empty");
        assertDifferentGuards("does everything except PetValidator check the max",
                "does PetValidator check everything except the max");
        assertDifferentGuards("is only PetValidator used for the max length",
                "is PetValidator used only for the max length");
        // free qualifiers still distinguish their values
        assertDifferentGuards("What does PetValidator do with valid names?",
                "What does PetValidator do with invalid names?");
        assertDifferentGuards("Does PetValidator check all fields?", "Does PetValidator check any field?");
        assertDifferentGuards("What happens on success in PetValidator?", "What happens on failure in PetValidator?");
    }

    @Test
    void repeatedIdentifiersKeepTheFullOrder() {
        assertThat(QuestionKey.guardSequence("Is the max of PetValidator below the min of PetValidator?"))
                .containsExactly("w:max", "id:petvalidator", "w:min", "id:petvalidator");
        assertDifferentGuards("Is the max of PetValidator below the min of PetValidator?",
                "Is the max below the min of PetValidator, PetValidator?");
        assertDifferentGuards("Max length in PetValidator, or PetValidator min length?",
                "Max length or min length in PetValidator, PetValidator?");
        assertDifferentGuards("PetValidator max and min, then PetValidator max",
                "PetValidator max, then PetValidator min and max");
        assertDifferentGuards("Is the max in PetValidator greater than the min in PetValidator?",
                "Is the min in PetValidator greater than the max in PetValidator?");
    }

    @Test
    void repeatedRolesKeepTheFullOrder() {
        assertDifferentGuards("What is the max an admin can grant an admin?",
                "What can an admin grant an admin at most?");
        assertDifferentGuards("max for a user, min for a user", "max and min for a user, a user");
        assertDifferentGuards("the max visits of a user and the min visits of a user",
                "the min visits of a user and the max visits of a user");
    }

    @Test
    void severalIdentifiersKeepTheirQualifiers() {
        assertDifferentGuards("maximum length in PetValidator and minimum length in OwnerValidator",
                "minimum length in PetValidator and maximum length in OwnerValidator");
        assertDifferentGuards(
                "According to PetValidator what is the max length, and according to OwnerValidator the min",
                "According to PetValidator what is the min length, and according to OwnerValidator the max");
        assertDifferentGuards("max length in PetValidator, OwnerValidator", "PetValidator, max length in OwnerValidator");
    }

    @Test
    void firstAndLastAreOrderSensitive() {
        String firstCheck = "What is the first check in PetValidator?";
        String checkFirst = "What does PetValidator check first?";
        String lastValidation = "What is the last validation in PetValidator?";
        String validateLast = "What does PetValidator validate last?";
        assertDifferentGuards(firstCheck, checkFirst);
        assertDifferentGuards(lastValidation, validateLast);
        assertDifferentGuards(firstCheck, lastValidation);
        assertDifferentGuards(checkFirst, validateLast);
        assertDifferentGuards("Is PetValidator the first validator?", "What is the first validator in PetValidator?");
        assertDifferentGuards("Is PetValidator the last validator?", "What is the last validator in PetValidator?");
        assertDifferentGuards("what runs before PetValidator", "what does PetValidator run before");
    }

    @Test
    void containmentAndActionVerbsAreOrderSensitive() {
        assertDifferentGuards("What runs inside OwnerController?", "What does OwnerController run inside?");
        assertDifferentGuards("What lives outside OwnerController?", "What does OwnerController live outside of?");
        assertDifferentGuards("What breaks if PetValidator fails?", "What fails if PetValidator breaks?");
        assertDifferentGuards("What does PetValidator reject?", "What rejects PetValidator?");
        assertDifferentGuards("What loads PetValidator?", "What does PetValidator load?");
        assertDifferentGuards("Which bean creates OwnerController?", "Which bean does OwnerController create?");
    }

    @Test
    void callerCalleeAndInheritanceStayProtectedWithTheFloatingRule() {
        assertDifferentGuards("who calls OwnerController.processFindForm",
                "what does OwnerController.processFindForm call");
        assertDifferentGuards("OwnerController.processFindForm is called by which methods",
                "who calls OwnerController.processFindForm");
        assertDifferentGuards("who are the callers of PetValidator", "who are the callees of PetValidator");
        assertDifferentGuards("does OwnerService extend BaseService", "does BaseService extend OwnerService");
        assertDifferentGuards("can an admin delete a VisitRecord", "can a user delete a VisitRecord");
        assertThat(QuestionKey.guardHash("which methods call OwnerController.processFindForm"))
                .isEqualTo(QuestionKey.guardHash("who calls OwnerController.processFindForm"));
    }
}
