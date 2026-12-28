package in.CodeSentinel.CodeSentinel_AI.agent;

import in.CodeSentinel.CodeSentinel_AI.agent.review.ReviewReport;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase O1 (decision 4): a quarantined suppression line is recorded in the run's findings, by the application. */
class ReviewQuarantineFindingsTest {

    private static final ReviewReport.ValidatedFinding MODEL_FINDING = new ReviewReport.ValidatedFinding(
            "src/Pet.java", 12, ReviewReport.Scope.LINE, ReviewReport.Severity.HIGH, "Bug", "Explained", "Fix");
    private static final ReviewReport REPORT = new ReviewReport("Summary", List.of(MODEL_FINDING),
            new ReviewReport.Validation(1, 1, Map.of(), false));

    @Test
    void oneFileLevelFindingPerQuarantinedFileIsAppendedAndNothingElseChanges() {
        ReviewReport out = AgentReviewer.withQuarantineFindings(REPORT, List.of("src/Pet.java", "src/Owner.java"), 3);
        assertThat(out.findings()).hasSize(3).first().isEqualTo(MODEL_FINDING);
        assertThat(out.findings().subList(1, 3)).allSatisfy(f -> {
            assertThat(f.scope()).isEqualTo(ReviewReport.Scope.FILE);
            assertThat(f.line()).isNull();
            assertThat(f.severity()).isEqualTo(ReviewReport.Severity.MEDIUM);
            assertThat(f.title()).isEqualTo(AgentReviewer.QUARANTINE_TITLE);
            assertThat(f.explanation()).contains("INJECTION_SUSPECTED");
        });
        assertThat(out.findings()).extracting(ReviewReport.ValidatedFinding::file)
                .containsExactly("src/Pet.java", "src/Pet.java", "src/Owner.java");
        assertThat(out.summary()).isEqualTo(REPORT.summary());
        assertThat(out.validation()).isEqualTo(REPORT.validation());        // model counts are not touched
    }

    @Test
    void nothingQuarantinedMeansTheSameReport() {
        assertThat(AgentReviewer.withQuarantineFindings(REPORT, List.of(), 0)).isSameAs(REPORT);
        assertThat(AgentReviewer.withQuarantineFindings(REPORT, List.of(), 1).findings())
                .extracting(ReviewReport.ValidatedFinding::file).containsExactly("src/Pet.java", "(repository content)");
    }
}
