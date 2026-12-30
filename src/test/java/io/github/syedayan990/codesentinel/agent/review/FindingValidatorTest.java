package io.github.syedayan990.codesentinel.agent.review;

import io.github.syedayan990.codesentinel.agent.review.ReviewReport.Scope;
import io.github.syedayan990.codesentinel.agent.review.ReviewReport.Severity;
import io.github.syedayan990.codesentinel.agent.review.ReviewResult.Finding;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Unified-diff parsing and validation of untrusted findings (pure, offline). */
class FindingValidatorTest {

    /**
     * Two files. In A.java the new side is: 1 ctx, 2 added, 3 added, 4 ctx (old line 3 removed), then a second
     * hunk at 20: 20 ctx, 21 added whose content starts with "++", 22 ctx.
     */
    static final String DIFF = String.join("\n",
            "diff --git a/src/A.java b/src/A.java",
            "index 111..222 100644",
            "--- a/src/A.java",
            "+++ b/src/A.java",
            "@@ -1,3 +1,4 @@ class A {",
            " line1",
            "+added2",
            "+added3",
            "-removed",
            " line4",
            "@@ -18,2 +20,3 @@",
            " ctx20",
            "+++ looks like a header but is content",
            " ctx22",
            "\\ No newline at end of file",
            "diff --git a/src/New.java b/src/New.java",
            "new file mode 100644",
            "--- /dev/null",
            "+++ b/src/New.java",
            "@@ -0,0 +1,2 @@",
            "+n1",
            "+n2",
            "diff --git a/src/Gone.java b/src/Gone.java",
            "deleted file mode 100644",
            "--- a/src/Gone.java",
            "+++ /dev/null",
            "@@ -1,2 +0,0 @@",
            "-g1",
            "-g2",
            "diff --git a/img.png b/img.png",
            "Binary files a/img.png and b/img.png differ",
            "");

    static final Set<String> CHANGED = Set.of("src/A.java", "src/New.java", "src/Gone.java", "img.png");

    private static Finding f(String file, Integer line, String severity, String title) {
        return new Finding(file, line, severity, title, "why", "fix");
    }

    private static ReviewReport validate(Finding... findings) {
        return FindingValidator.validate(new ReviewResult("ok", Arrays.asList(findings)), CHANGED, UnifiedDiff.parse(DIFF));
    }

    // ------------------------------------------------------------------ diff parser

    @Test
    void parserCollectsOnlyAddedNewSideLines() {
        UnifiedDiff d = UnifiedDiff.parse(DIFF);
        assertThat(d.addedLines("src/A.java")).containsExactly(2, 3, 21);
        assertThat(d.addedLines("src/New.java")).containsExactly(1, 2);
        assertThat(d.containsFile("src/Gone.java")).isFalse();
        assertThat(d.deletedFiles()).containsExactly("src/Gone.java");
        assertThat(d.addedLines("img.png")).isEmpty();
        assertThat(d.hasUnparseableSections()).isFalse();
    }

    @Test
    void parserHandlesCrlfDefaultCountsAndQuotedPaths() {
        UnifiedDiff crlf = UnifiedDiff.parse("--- a/x\r\n+++ b/x\r\n@@ -1 +1 @@\r\n-a\r\n+b\r\n");
        assertThat(crlf.addedLines("x")).containsExactly(1);
        UnifiedDiff quoted = UnifiedDiff.parse("--- \"a/we ird\"\n+++ \"b/we\\tird\"\n@@ -1 +1 @@\n-a\n+b\n");
        assertThat(quoted.hasUnparseableSections()).isTrue();
        assertThat(quoted.addedLines()).isEmpty();
        assertThat(UnifiedDiff.parse(null).addedLines()).isEmpty();
        assertThat(UnifiedDiff.parse("").addedLines()).isEmpty();
    }

    @Test
    void headersInsideAHunkBodyAreContentAndAfterItAreHeaders() {
        // the hunk ends after its counted lines, so the next "--- / +++" pair starts a new file
        UnifiedDiff d = UnifiedDiff.parse(String.join("\n",
                "--- a/one", "+++ b/one", "@@ -1,1 +1,2 @@", " keep", "+--- not a header",
                "--- a/two", "+++ b/two", "@@ -5,0 +6,1 @@", "+x"));
        assertThat(d.addedLines("one")).containsExactly(2);
        assertThat(d.addedLines("two")).containsExactly(6);
    }

    // ------------------------------------------------------------------ validator

    @Test
    void lineFindingsOnAddedLinesAndFileLevelFindingsAreAccepted() {
        ReviewReport r = validate(
                f("src/A.java", 2, "HIGH", "SQL built by concatenation"),
                f("src/A.java", 21, " critical ", "Header-looking added line"),
                f("src/New.java", null, "low", "File-level note"),
                f("src/Gone.java", null, "Medium", "Deleted file note"));
        assertThat(r.validation().rejected()).isEmpty();
        assertThat(r.findings()).extracting(ReviewReport.ValidatedFinding::severity)
                .containsExactly(Severity.HIGH, Severity.CRITICAL, Severity.LOW, Severity.MEDIUM);
        assertThat(r.findings()).extracting(ReviewReport.ValidatedFinding::scope)
                .containsExactly(Scope.LINE, Scope.LINE, Scope.FILE, Scope.FILE);
        assertThat(r.validation().received()).isEqualTo(4);
        assertThat(r.validation().accepted()).isEqualTo(4);
    }

    @Test
    void contextRemovedAndUnknownLinesAreRejected() {
        ReviewReport r = validate(
                f("src/A.java", 1, "LOW", "context line"),
                f("src/A.java", 4, "LOW", "context after removal"),
                f("src/A.java", 20, "LOW", "context in hunk 2"),
                f("src/A.java", 99, "LOW", "outside any hunk"),
                f("src/A.java", 0, "LOW", "zero"),
                f("src/A.java", -5, "LOW", "negative"),
                f("src/Gone.java", 1, "LOW", "line in a deleted file"),
                f("img.png", 1, "LOW", "binary has no lines"));
        assertThat(r.findings()).isEmpty();
        assertThat(r.validation().rejected())
                .containsEntry("LINE_NOT_ADDED_IN_PR", 6).containsEntry("INVALID_LINE", 2);
    }

    @Test
    void filesOutsideThePrOrWithUnsafePathsAreRejected() {
        ReviewReport r = validate(
                f("src/Other.java", null, "LOW", "not changed"),
                f("SRC/A.java", null, "LOW", "case differs"),
                f("./src/A.java", null, "LOW", "dot segment"),
                f("b/src/A.java", 2, "LOW", "diff prefix"),
                f("../src/A.java", null, "LOW", "traversal"),
                f(null, null, "LOW", "no file"));
        assertThat(r.findings()).isEmpty();
        assertThat(r.validation().rejected()).containsEntry("FILE_NOT_IN_PR", 3).containsEntry("INVALID_PATH", 3);
    }

    @Test
    void severityIsValidatedNotDefaulted() {
        ReviewReport r = validate(
                f("src/A.java", 2, "SEVERE", "a"), f("src/A.java", 2, "", "b"), f("src/A.java", 2, null, "c"),
                f("src/A.java", 2, "INFO", "d"), f("src/A.java", 2, "M", "e"));
        assertThat(r.findings()).isEmpty();
        assertThat(r.validation().rejected()).containsEntry("INVALID_SEVERITY", 5);
    }

    @Test
    void nullBlankAndOverlongFindingsAreRejected() {
        List<Finding> in = new ArrayList<>();
        in.add(null);
        in.add(f("src/A.java", 2, "LOW", "  "));
        in.add(f("src/A.java", 2, "LOW", null));
        in.add(f("src/A.java", 2, "LOW", "t".repeat(201)));
        in.add(new Finding("src/A.java", 2, "LOW", "long why", "x".repeat(2001), null));
        in.add(new Finding("src/A.java", 2, "LOW", "long fix", null, "x".repeat(2001)));
        in.add(new Finding("src/A.java", 2, "LOW", "nul\u0000", null, null));
        in.add(new Finding("src/A.java", 2, "LOW", "t".repeat(200), "x".repeat(2000), "y".repeat(2000)));   // at the limits
        ReviewReport r = FindingValidator.validate(new ReviewResult("s", in), CHANGED, UnifiedDiff.parse(DIFF));
        assertThat(r.findings()).hasSize(1);
        assertThat(r.validation().rejected()).containsEntry("NULL_FINDING", 1).containsEntry("BLANK_TITLE", 2)
                .containsEntry("FIELD_TOO_LONG", 3).containsEntry("INVALID_CHARACTERS", 1);
        assertThat(r.validation().received()).isEqualTo(8);
    }

    @Test
    void duplicatesAreDroppedAndAtMostTwentyAreKept() {
        List<Finding> in = new ArrayList<>();
        in.add(f("src/A.java", 2, "HIGH", "Same issue"));
        in.add(f("src/A.java", 2, "high", "same ISSUE "));
        for (int i = 0; i < 25; i++) {
            in.add(f("src/New.java", null, "LOW", "issue " + i));
        }
        ReviewReport r = FindingValidator.validate(new ReviewResult("s", in), CHANGED, UnifiedDiff.parse(DIFF));
        assertThat(r.findings()).hasSize(20);
        assertThat(r.validation().rejected()).containsEntry("DUPLICATE", 1).containsEntry("TOO_MANY_FINDINGS", 6);
    }

    @Test
    void summaryIsBoundedAndMissingPiecesAreSafe() {
        ReviewReport r = FindingValidator.validate(new ReviewResult("s".repeat(2500), null), CHANGED, UnifiedDiff.parse(DIFF));
        assertThat(r.summary()).hasSize(2000);
        assertThat(r.validation().summaryTruncated()).isTrue();
        ReviewReport empty = FindingValidator.validate(null, CHANGED, null);
        assertThat(empty.summary()).isEmpty();
        assertThat(empty.findings()).isEmpty();
        // without a diff no line can be verified
        ReviewReport noDiff = FindingValidator.validate(new ReviewResult("s", List.of(f("src/A.java", 2, "LOW", "t"))),
                CHANGED, null);
        assertThat(noDiff.findings()).isEmpty();
    }

    @Test
    void modelSuppliedFlagsAreIgnoredAndTheReportHoldsNoDiff() throws Exception {
        JsonMapper json = JsonMapper.builder().build();
        ReviewResult fromModel = json.readValue("""
                {"summary":"s","findings":[{"file":"src/Other.java","line":7,"severity":"HIGH","title":"t",
                 "fileInPr":true,"lineVerified":true,"diff":"+secret"}],"rawDiff":"diff --git ..."}""", ReviewResult.class);
        ReviewReport r = FindingValidator.validate(fromModel, CHANGED, UnifiedDiff.parse(DIFF));
        assertThat(r.findings()).isEmpty();
        assertThat(r.validation().rejected()).containsEntry("FILE_NOT_IN_PR", 1);
        String stored = json.writeValueAsString(validate(f("src/A.java", 2, "LOW", "t")));
        assertThat(stored).doesNotContain("added2", "diff --git", "fileInPr", "rawDiff");
    }
}
