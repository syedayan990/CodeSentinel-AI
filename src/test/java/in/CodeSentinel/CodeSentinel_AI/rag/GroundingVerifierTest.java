package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.rag.GroundingVerifier.Outcome;
import org.junit.jupiter.api.Test;

import java.util.List;

import static in.CodeSentinel.CodeSentinel_AI.rag.RagTestFixtures.chunk;
import static in.CodeSentinel.CodeSentinel_AI.rag.RagTestFixtures.scored;
import static org.assertj.core.api.Assertions.assertThat;

/** Phase 1: grounded is true only when every claim is backed by cited, existing evidence. */
class GroundingVerifierTest {

    private final GroundingVerifier verifier = new GroundingVerifier(new CitationExtractor());

    private static final List<ScoredChunk> EXCERPTS = List.of(
            scored(chunk(1, "src/main/java/acme/PermissionFilter.java", "PermissionFilter.requireIndexedRepo", """
                    public Repo requireIndexedRepo(Long userId, Long repoId) {
                        Repo repo = repoRepository.findById(repoId)
                                .filter(r -> Objects.equals(r.getUserId(), userId))
                                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "REPO_NOT_FOUND", "Repository not found."));
                        if (repo.getLastIndexedSha() == null) {
                            throw new ApiException(HttpStatus.CONFLICT, "REPO_NOT_INDEXED", "Not indexed.");
                        }
                        return repo;
                    }""")),
            scored(chunk(2, "src/main/java/acme/Totals.java", "Totals.sum", """
                    static int sum(int[] items) {
                        int total = items[0];
                        for (int i = 1; i < items.length; i++) total += items[i];
                        return total;
                    }""")));

    // ---- supported answers ---------------------------------------------------------------

    @Test
    void supportedAnswerWithCitationsIsGrounded() {
        String answer = "`requireIndexedRepo` loads the repo with `findById` and filters it by `getUserId` [1]. "
                + "If `getLastIndexedSha` is null it throws `REPO_NOT_INDEXED` [1].";

        assertThat(verifier.verify(answer, EXCERPTS)).isEqualTo(Outcome.GROUNDED);
    }

    @Test
    void groupedAdjacentAndTrailingCitationsCountForTheirClaim() {
        assertThat(verifier.verify("Both helpers live in the acme package [1, 2].", EXCERPTS))
                .isEqualTo(Outcome.GROUNDED);
        assertThat(verifier.verify("Both helpers live in the acme package [1][2].", EXCERPTS))
                .isEqualTo(Outcome.GROUNDED);
        assertThat(verifier.verify("The sum helper adds every element together. [2]", EXCERPTS))
                .isEqualTo(Outcome.GROUNDED);
    }

    @Test
    void codeWithArrayIndexesQuotedFromAnExcerptIsGrounded() {
        String answer = "The `sum` method starts from the first element [2]:\n"
                + "```java\nint total = items[0];\nfor (int i = 1; i < items.length; i++) total += items[i];\n```\n"
                + "It returns the accumulated `total` value [2].";

        assertThat(verifier.verify(answer, EXCERPTS)).isEqualTo(Outcome.GROUNDED);
    }

    @Test
    void hinglishAnswerWithCitationsIsGrounded() {
        String answer = "`requireIndexedRepo` method repo ko `findById` se load karta hai [1].";

        assertThat(verifier.verify(answer, EXCERPTS)).isEqualTo(Outcome.GROUNDED);
    }

    @Test
    void shortLeadInsAndHeadingsAreNotClaims() {
        String answer = "## Summary\nHere is how it works:\n- `sum` iterates over every item in the array [2].";

        assertThat(verifier.verify(answer, EXCERPTS)).isEqualTo(Outcome.GROUNDED);
    }

    // ---- markdown-emphasised lead-ins (regression: trailing ** / * / __ / _ hid the colon) ----

    private static final String CITED_BODY =
            "\n`requireIndexedRepo` loads the repo with `findById` and filters it by `getUserId` [1].";

    @Test
    void plainLeadInEndingWithColonIsNotAClaim() {
        assertThat(verifier.verify("How the repository lookup works:" + CITED_BODY, EXCERPTS))
                .isEqualTo(Outcome.GROUNDED);
    }

    @Test
    void boldLeadInEndingWithColonIsNotAClaim() {
        assertThat(verifier.verify("**How the repository lookup works:**" + CITED_BODY, EXCERPTS))
                .isEqualTo(Outcome.GROUNDED);
        assertThat(verifier.verify("__How the repository lookup works:__" + CITED_BODY, EXCERPTS))
                .isEqualTo(Outcome.GROUNDED);
    }

    @Test
    void italicAndBoldItalicLeadInsEndingWithColonAreNotClaims() {
        assertThat(verifier.verify("*How the repository lookup works:*" + CITED_BODY, EXCERPTS))
                .isEqualTo(Outcome.GROUNDED);
        assertThat(verifier.verify("_How the repository lookup works:_" + CITED_BODY, EXCERPTS))
                .isEqualTo(Outcome.GROUNDED);
        assertThat(verifier.verify("***How the repository lookup works:***" + CITED_BODY, EXCERPTS))
                .isEqualTo(Outcome.GROUNDED);
    }

    @Test
    void emphasisedFactualSentenceWithoutCitationIsStillRejected() {
        for (String uncited : List.of(
                "**The filter also writes an audit record for every request.**",
                "**The filter also writes an audit record for every request**",
                "*The filter also writes an audit record for every request.*",
                "**Note:** the filter also writes an audit record for every request.",
                "**Note:** the filter also writes an audit record for every request")) {
            assertThat(verifier.verify(uncited + CITED_BODY, EXCERPTS)).as(uncited)
                    .isEqualTo(Outcome.UNCITED_CLAIM);
        }
    }

    @Test
    void emphasisedLeadInDoesNotHideAnUncitedClaimOrUnsupportedIdentifierThatFollows() {
        assertThat(verifier.verify("**How the repository lookup works:**\n"
                + "It also writes an audit record for every request.", EXCERPTS))
                .isEqualTo(Outcome.NO_CITATIONS);
        assertThat(verifier.verify("**How the repository lookup works:**\n"
                + "`requireIndexedRepo` calls `auditLog` for every request [1].", EXCERPTS))
                .isEqualTo(Outcome.UNSUPPORTED_IDENTIFIER);
    }

    // ---- not grounded ----------------------------------------------------------------------

    @Test
    void answerWithoutAnyCitationIsNotGrounded() {
        assertThat(verifier.verify("The filter checks the repository owner before loading it.", EXCERPTS))
                .isEqualTo(Outcome.NO_CITATIONS);
    }

    @Test
    void claimWithoutCitationIsNotGroundedEvenIfAnotherClaimIsCited() {
        String answer = "`requireIndexedRepo` filters the repository by owner [1]. "
                + "It also writes an audit record for every request.";

        assertThat(verifier.verify(answer, EXCERPTS)).isEqualTo(Outcome.UNCITED_CLAIM);
    }

    @Test
    void citationToAnExcerptThatDoesNotExistIsNotGrounded() {
        String answer = "`requireIndexedRepo` filters by owner [1] and caches the result [5].";

        assertThat(verifier.verify(answer, EXCERPTS)).isEqualTo(Outcome.INVALID_CITATION);
    }

    @Test
    void identifierMissingFromTheCitedExcerptIsNotGrounded() {
        // findById exists in excerpt 1, but the claim cites excerpt 2.
        assertThat(verifier.verify("The total is loaded with `findById` before summing [2].", EXCERPTS))
                .isEqualTo(Outcome.UNSUPPORTED_IDENTIFIER);
        // Hallucinated method that is in no excerpt.
        assertThat(verifier.verify("The filter calls `validateOwnership` first [1].", EXCERPTS))
                .isEqualTo(Outcome.UNSUPPORTED_IDENTIFIER);
        // CamelCase in prose (no backticks) is checked too.
        assertThat(verifier.verify("Ownership is enforced by OwnershipGuard in this code [1].", EXCERPTS))
                .isEqualTo(Outcome.UNSUPPORTED_IDENTIFIER);
    }

    @Test
    void fencedCodeNotPresentInAnyExcerptIsNotGrounded() {
        String answer = "The sum helper is implemented like this [2]:\n"
                + "```java\nreturn Arrays.stream(items).sum();\n```";

        assertThat(verifier.verify(answer, EXCERPTS)).isEqualTo(Outcome.UNSUPPORTED_CODE);
    }

    @Test
    void arrayIndexesInProseAreNeitherCitationsNorEvidence() {
        // items[1] must not be read as a citation to excerpt 1; the claim itself has none.
        assertThat(verifier.verify("The loop reads items[1] and then items[2] in order.", EXCERPTS))
                .isEqualTo(Outcome.NO_CITATIONS);
    }

    @Test
    void emptyAnswerOrNoExcerptsIsNotGrounded() {
        assertThat(verifier.verify("", EXCERPTS)).isEqualTo(Outcome.NO_CITATIONS);
        assertThat(verifier.verify("Something cited here [1].", List.of())).isEqualTo(Outcome.NO_CITATIONS);
    }

    // ---- identifier helpers ------------------------------------------------------------------

    @Test
    void identifierExtractionAndWholeWordMatching() {
        assertThat(GroundingVerifier.identifiersIn("Call `repo.findById(id)` then getUserId and snake_case_name()"))
                .contains("repo.findById", "id", "getUserId", "snake_case_name");
        assertThat(GroundingVerifier.identifiersIn("The service validates the request [1]."))
                .isEmpty();

        assertThat(GroundingVerifier.mentions("int applyDiscount() {}", "apply")).isFalse();
        assertThat(GroundingVerifier.mentions("void apply() {}", "apply()")).isTrue();
        assertThat(GroundingVerifier.mentions("class Refund { void apply() {} }", "Refund.apply")).isTrue();
    }
}
