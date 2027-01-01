package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.rag.GroundingVerifier.Outcome;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.chunk;
import static io.github.syedayan990.codesentinel.rag.RagTestFixtures.scored;
import static org.assertj.core.api.Assertions.assertThat;

/** grounded is true only when every claim is backed by cited, existing evidence. */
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

    // markdown-emphasised lead-ins (regression: trailing ** / * / __ / _ hid the colon)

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

    private static final String CITED = "`requireIndexedRepo` throws `REPO_NOT_INDEXED` when nothing is indexed [1].";

    @Test
    void theGapLineIsExemptFromTheCitationRule() {
        assertThat(verifier.verify(CITED + "\nNot shown in the indexed code: how the index is rebuilt.", EXCERPTS))
                .isEqualTo(Outcome.GROUNDED);
        // decorated forms are recognised too
        assertThat(verifier.verify(CITED + "\n- **Not shown in the indexed code:** the retry policy.", EXCERPTS))
                .isEqualTo(Outcome.GROUNDED);
        assertThat(verifier.verify(CITED + "\n> Not shown in the indexed code: the retry policy.", EXCERPTS))
                .isEqualTo(Outcome.GROUNDED);
    }

    @Test
    void anyOtherUncitedSentenceIsStillAnUncitedClaim() {
        assertThat(verifier.verify(CITED + "\nThe index is rebuilt every night by a scheduler.", EXCERPTS))
                .isEqualTo(Outcome.UNCITED_CLAIM);
        // the marker must start the line: mentioning it mid-sentence exempts nothing
        assertThat(verifier.verify(CITED + "\nThe rebuild is Not shown in the indexed code: it runs nightly.", EXCERPTS))
                .isEqualTo(Outcome.UNCITED_CLAIM);
    }

    @Test
    void gapLineIdentifiersMustComeFromTheQuestionOrTheExcerpts() {
        String fromQuestion = CITED + "\nNot shown in the indexed code: where `IndexScheduler` runs.";
        assertThat(verifier.verify(fromQuestion, EXCERPTS, "How does IndexScheduler rebuild the index?"))
                .isEqualTo(Outcome.GROUNDED);
        assertThat(verifier.verify(fromQuestion, EXCERPTS, "How is the index rebuilt?"))
                .as("invented identifier presented as a fact").isEqualTo(Outcome.UNSUPPORTED_IDENTIFIER);
        // an identifier that is in some supplied excerpt (not necessarily a cited one) is fine
        assertThat(verifier.verify(CITED + "\nNot shown in the indexed code: callers of `Totals.sum`.", EXCERPTS, "q"))
                .isEqualTo(Outcome.GROUNDED);
    }

    @Test
    void aGapLineInsideFencedCodeIsCodeNotAGapLine() {
        String answer = CITED + "\n```\nNot shown in the indexed code: x\n```";
        assertThat(GapLine.gapLines(answer)).isEmpty();
        assertThat(verifier.verify(answer, EXCERPTS)).isEqualTo(Outcome.UNSUPPORTED_CODE);
    }

    @Test
    void gapLineHelpersRemoveWholeLinesOnly() {
        String answer = "A [1].\nNot shown in the indexed code: how `X` and `Y` work.\n";
        assertThat(GapLine.gapLines(answer)).containsExactly("Not shown in the indexed code: how `X` and `Y` work.");
        assertThat(GapLine.withoutGapLines(answer)).isEqualTo("A [1].\n");
        assertThat(GapLine.withoutGapLines("Not shown in the indexed code: everything.")).isBlank();
        assertThat(GapLine.isGapLine("not shown in the indexed code: lower case")).as("fixed marker").isFalse();
    }

    @Test
    void onlyAGapLineIsARefusalButEmptyOutputKeepsItsOldMeaning() {
        assertThat(RagService.isNotFound("Not shown in the indexed code: how refunds are audited.", false)).isTrue();
        assertThat(RagService.isNotFound("Refunds use apply [1].\nNot shown in the indexed code: audits.", true))
                .isFalse();
        assertThat(RagService.isNotFound("", false)).as("unchanged: empty output is not the gap rule").isFalse();
    }

    @Test
    void shapeHeadingsAndShortHeadingsAreLabels() {
        String answer = """
                The filter checks the owner before anything else [1].

                ### Purpose
                It rejects a repository that belongs to another user [1].

                ### What it does here
                It throws `REPO_NOT_INDEXED` when the repository has no indexed commit [1].

                ### Why it is needed
                It stops a caller from reading code that was never indexed [1].

                #### Totals helper
                The `sum` helper adds every element together [2].""";
        assertThat(verifier.verify(answer, EXCERPTS)).isEqualTo(Outcome.GROUNDED);
    }

    @Test
    void anUncitedFactualHeadingIsStillAnUncitedClaim() {
        String answer = """
                ### Grafana is used for alerts
                The filter checks the owner before anything else [1].""";
        assertThat(verifier.verify(answer, EXCERPTS)).isEqualTo(Outcome.UNCITED_CLAIM);
    }

    @Test
    void aFactualHeadingWithACitationIsAcceptedAsAClaim() {
        assertThat(verifier.verify("### The filter rejects unindexed repositories [1]\nIt throws an error [1].",
                EXCERPTS)).isEqualTo(Outcome.GROUNDED);
    }

    @Test
    void boldLabelLinesAreLabels() {
        String answer = """
                **Ownership check**
                The filter compares the owner id of the repository [1].

                **Main components:**
                - `PermissionFilter` loads and checks the repository [1].
                - **Totals:** the `sum` helper adds every element together [2].""";
        assertThat(verifier.verify(answer, EXCERPTS)).isEqualTo(Outcome.GROUNDED);
    }

    @Test
    void aLongUncitedBoldLineIsStillAClaim() {
        assertThat(verifier.verify("**The filter always rejects unknown repositories**\nIt checks owners [1].",
                EXCERPTS)).isEqualTo(Outcome.UNCITED_CLAIM);
    }

    @Test
    void everyTableBodyRowIsAClaimThatNeedsItsOwnCitation() {
        String cited = """
                The two helpers are listed below [1][2].

                | Symbol | File | Role |
                |---|---|---|
                | `requireIndexedRepo` | `PermissionFilter.java` | loads the repo [1] |
                | `sum` | `Totals.java` | adds items [2] |""";
        assertThat(verifier.verify(cited, EXCERPTS)).isEqualTo(Outcome.GROUNDED);

        String oneRowUncited = cited.replace("| adds items [2] |", "| adds items |");
        assertThat(verifier.verify(oneRowUncited, EXCERPTS)).isEqualTo(Outcome.UNCITED_CLAIM);

        // even a short row is a claim: two words, no citation
        String shortRow = cited.replace("| `sum` | `Totals.java` | adds items [2] |", "| sum | adds |");
        assertThat(verifier.verify(shortRow, EXCERPTS)).isEqualTo(Outcome.UNCITED_CLAIM);
    }

    @Test
    void aTableRowNamingCodeItsCitationDoesNotShowIsUnsupported() {
        String answer = """
                | Symbol | Role |
                | --- | --- |
                | `sum` | adds items [1] |""";       // sum is in excerpt 2, not 1
        assertThat(verifier.verify(answer, EXCERPTS)).isEqualTo(Outcome.UNSUPPORTED_IDENTIFIER);
    }

    @Test
    void theTableHeaderRowNeedsNoCitationEvenWithFourOrMoreWords() {
        String answer = """
                | Symbol name | Source file | Role in code | Notes here |
                | :--- | :---: | ---: | --- |
                | `sum` | `Totals.java` | adds items | helper [2] |""";
        assertThat(verifier.verify(answer, EXCERPTS)).isEqualTo(Outcome.GROUNDED);
    }

    @Test
    void eachListItemIsItsOwnClaim() {
        String answer = """
                1. The filter loads the repository by id [1].
                2. The filter throws when nothing was indexed yet.
                3. The sum helper adds every element together [2].""";
        assertThat(verifier.verify(answer, EXCERPTS)).as("item 2's claim is not covered by items 1 or 3")
                .isEqualTo(Outcome.UNCITED_CLAIM);

        String nested = """
                - The filter loads the repository by id [1].
                  - It compares the owner id of the repository [1].
                - The sum helper adds every element together [2].""";
        assertThat(verifier.verify(nested, EXCERPTS)).isEqualTo(Outcome.GROUNDED);
    }

    @Test
    void fencedCodeInAStructuredAnswerMustStillComeFromTheExcerpts() {
        String supported = """
                ### Steps
                1. The method starts from the first element [2].
                ```java
                int total = items[0];
                ```""";
        assertThat(verifier.verify(supported, EXCERPTS)).isEqualTo(Outcome.GROUNDED);
        String invented = supported.replace("int total = items[0];", "int total = computeEverything(items);");
        assertThat(verifier.verify(invented, EXCERPTS)).isEqualTo(Outcome.UNSUPPORTED_CODE);
    }

    @Test
    void labelHelpers() {
        assertThat(GroundingVerifier.isLabel("Why it is needed")).isTrue();
        assertThat(GroundingVerifier.isLabel("Tech stack:")).isTrue();
        assertThat(GroundingVerifier.isLabel("Grafana is used for alerts")).isFalse();
        assertThat(GroundingVerifier.isTableSeparator("|---|---|")).isTrue();
        assertThat(GroundingVerifier.isTableSeparator("| :--- | ---: |")).isTrue();
        assertThat(GroundingVerifier.isTableSeparator("| a | b |")).isFalse();
        assertThat(GroundingVerifier.isTableRow("| a | b |")).isTrue();
        assertThat(GroundingVerifier.isTableRow("a | b")).isFalse();
    }

    private static final List<ScoredChunk> PYTHON = List.of(scored(chunk(1, "app/cart.py", "Cart.get_total", """
            def get_total(self):
                if not self.items:
                    return
                return sum(item.price for item in self.items)""")));

    private static final List<ScoredChunk> GO = List.of(scored(chunk(1, "internal/server.go", "Server.Route", """
            func (s *Server) Route(path string) (string, error) {
            	if path == "" {
            		return "", errors.New("empty path")
            	}
            	return s.prefix + path, nil
            }""")));

    private static final List<ScoredChunk> SCRIPT = List.of(scored(chunk(1, "src/store.ts", "useCart", """
            export function useCart() {
              const store = this.$store;
              if (!store) return null;
              return store.state.cart;
            }""")));

    @Test
    void aPythonAnswerMayNameItsKeywordsButNotAnInventedFunction() {
        assertThat(verifier.verify("`get_total` returns `None` when `self.items` is empty [1].", PYTHON))
                .isEqualTo(Outcome.GROUNDED);
        assertThat(verifier.verify("`get_total` applies `calculate_discount` to every item [1].", PYTHON))
                .isEqualTo(Outcome.UNSUPPORTED_IDENTIFIER);
        assertThat(verifier.verify("The total is computed by calculate_discount first [1].", PYTHON))
                .isEqualTo(Outcome.UNSUPPORTED_IDENTIFIER);
    }

    @Test
    void aGoAnswerMayNameNilAndErrorButNotAnInventedMethod() {
        assertThat(verifier.verify("`Server.Route` returns `nil` as its `error` for a non-empty `path` [1].", GO))
                .isEqualTo(Outcome.GROUNDED);
        assertThat(verifier.verify("`Server.Route` calls `Server.Shutdown` on an empty path [1].", GO))
                .isEqualTo(Outcome.UNSUPPORTED_IDENTIFIER);
    }

    @Test
    void aTypeScriptAnswerIsCheckedForDollarNamesInProseToo() {
        assertThat(verifier.verify("`useCart` reads $store and returns `null` when it is `undefined` [1].", SCRIPT))
                .isEqualTo(Outcome.GROUNDED);
        assertThat(verifier.verify("`useCart` falls back to $cart when the store is missing [1].", SCRIPT))
                .isEqualTo(Outcome.UNSUPPORTED_IDENTIFIER);
        assertThat(verifier.verify("`useCart` is wrapped by `useCartStore` in every page [1].", SCRIPT))
                .isEqualTo(Outcome.UNSUPPORTED_IDENTIFIER);
    }

    @Test
    void aJavaAnswerGetsNoneOfTheOtherLanguagesKeywords() {
        // the Python words are ignored only beside a Python excerpt
        assertThat(verifier.verify("`sum` returns `None` when `items` is empty [2].", EXCERPTS))
                .isEqualTo(Outcome.UNSUPPORTED_IDENTIFIER);
        assertThat(verifier.verify("`sum` returns `nil` when `items` is empty [2].", EXCERPTS))
                .isEqualTo(Outcome.UNSUPPORTED_IDENTIFIER);
        assertThat(GroundingVerifier.languageNoise(EXCERPTS, java.util.Set.of(1, 2))).isEmpty();
        assertThat(GroundingVerifier.languageNoise(PYTHON, java.util.Set.of(1))).contains("None", "self")
                .doesNotContain("nil");
    }
}
