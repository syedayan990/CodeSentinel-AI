package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.rag.GateCalibrationIT.Measured;
import in.CodeSentinel.CodeSentinel_AI.rag.GateCalibrationIT.Question;
import in.CodeSentinel.CodeSentinel_AI.rag.GateCalibrationIT.Row;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Answer-policy fix issue 6 (extended in Phase O3): the calibration report's math, offline. No database, no embeddings;
 * the live {@link GateCalibrationIT} stays disabled by default.
 *
 * <p>Phase O3 updated three expectations, each because the requested behaviour changed (not to make a test pass):
 * the threshold list is now 0.30-0.90 in steps of 0.02 (it was 0.55-0.85 in steps of 0.05); the report table now has
 * NOT_FOUND recall / precision and calls-saved columns in percent; and the "no recommendation" case moved its far
 * question from 0.90 to 0.95, because 0.90 is now itself a threshold. Synthetic distances are offset by 0.001 so no
 * assertion depends on a value sitting exactly on a threshold.
 *
 * <p>After the first live O3 run the selection rule was refined by user decision (asymmetric cost: a wrong "not found"
 * is worse than one extra model call): keep 100 % of the TUNE answerable questions, refuse the most NOT_FOUND ones,
 * lowest threshold among ties. The fixture's recommendation therefore moved from 0.60 (>= 95 % rule) to 0.80; the
 * 95 % rule is still asserted, as the reported alternative.
 */
class GateCalibrationMathTest {

    /** A question let through when bypassed or when its distance is within the threshold (as the gate does). */
    private static Measured m(String id, boolean answerable, Double distance, boolean bypass) {
        return m(id, answerable, distance, bypass, GateCalibrationIT.TUNE);
    }

    private static Measured m(String id, boolean answerable, Double distance, boolean bypass, String split) {
        Map<Double, Boolean> at = new LinkedHashMap<>();
        for (double t : GateCalibrationIT.THRESHOLDS) {
            at.put(t, bypass || (distance != null && distance <= t));
        }
        return new Measured(id, answerable, distance, at, split);
    }

    private static Row at(List<Row> rows, double threshold) {
        return rows.stream().filter(r -> r.threshold() == threshold).findFirst().orElseThrow();
    }

    /** 49 near answerable, one far answerable, three refusable NOT_FOUND questions and one bypassed one. */
    private static List<Measured> tuneFixture() {
        List<Measured> ms = new ArrayList<>();
        for (int i = 0; i < 49; i++) {
            ms.add(m("A" + i, true, 0.401 + i * 0.004, false));     // answerable: 0.401 .. 0.593
        }
        ms.add(m("A49", true, 0.781, false));                       // one far answerable question
        ms.add(m("U1", false, 0.621, false));
        ms.add(m("U2", false, 0.721, false));
        ms.add(m("U3", false, 0.891, false));
        ms.add(m("U4", false, 0.95, true));                         // bypassed (e.g. a literal): always passes
        return ms;
    }

    @Test
    void theLiveCalibrationIsOptInLikeTheBenchmark() {
        EnabledIfSystemProperty enabled = GateCalibrationIT.class.getAnnotation(EnabledIfSystemProperty.class);
        assertThat(enabled.named()).isEqualTo(RetrievalBenchmarkIT.OPT_IN);
        assertThat(enabled.matches()).isEqualTo("true");
    }

    @Test
    void thresholdsRunFromPointThreeToPointNineInStepsOfPointZeroTwo() {
        double[] t = GateCalibrationIT.THRESHOLDS;
        assertThat(t).hasSize(31);
        assertThat(t[0]).isEqualTo(0.30);
        assertThat(t[30]).isEqualTo(0.90);
        for (int i = 1; i < t.length; i++) {
            assertThat(t[i] - t[i - 1]).isCloseTo(0.02, within(1e-9));
        }
        assertThat(t).contains(0.60, 0.80).doesNotContain(0.55);
        assertThat(GateCalibrationIT.ALT_MIN_RECALL).isEqualTo(0.95);
    }

    @Test
    void recallNotFoundPrecisionRecallCallsSavedAndTheThresholdKeepingEveryAnswerableQuestion() {
        List<Measured> ms = tuneFixture();
        List<Row> rows = GateCalibrationIT.sweep(ms);

        Row at58 = at(rows, 0.58);
        assertThat(at58.answerablePassed()).isEqualTo(45);          // 0.401..0.577 (i = 0..44): 90 % < 95 %
        Row at60 = at(rows, 0.60);
        assertThat(at60.answerablePassed()).isEqualTo(49);
        assertThat(at60.recall()).isEqualTo(49 / 50.0);
        assertThat(at60.unanswerableRefused()).isEqualTo(3);        // U1, U2, U3 refused; U4 bypassed
        assertThat(at60.precision()).isEqualTo(49 / 50.0);          // answerable among the 50 let through
        assertThat(at60.answerableRefused()).isEqualTo(1);          // A49
        assertThat(at60.callsSaved()).isEqualTo(4);                 // A49, U1, U2, U3 skip the answer call
        assertThat(at60.notFoundRecall()).isEqualTo(3 / 4.0);
        assertThat(at60.notFoundPrecision()).isEqualTo(3 / 4.0);    // 3 of the 4 refused are really NOT_FOUND
        // 100 % answerable recall first holds at 0.80 (A49 at 0.781); 0.80 .. 0.88 all refuse only U3 (a tie), so the
        // lowest of them is chosen. The earlier >= 95 % rule would have stopped at 0.60 and refused A49.
        assertThat(GateCalibrationIT.recommended(rows)).isEqualTo(0.80);
        assertThat(GateCalibrationIT.alternativeAtLeast95(rows)).isEqualTo(0.60);
        assertThat(at(rows, 0.80).unanswerableRefused()).isEqualTo(at(rows, 0.88).unanswerableRefused()).isEqualTo(1);

        Row at88 = at(rows, 0.88);
        assertThat(at88.recall()).isEqualTo(1.0);
        assertThat(at88.unanswerableRefused()).isEqualTo(1);        // only U3
        assertThat(at88.notFoundPrecision()).isEqualTo(1.0);
        Row at90 = at(rows, 0.90);
        assertThat(at90.callsSaved()).isZero();
        assertThat(at90.notFoundPrecision()).isNaN();               // nothing refused: precision undefined

        String report = GateCalibrationIT.report(ms, rows, 0.80);
        assertThat(report).contains("Set app.rag.max-distance to 0.80")
                .contains("| **0.80** | 50/50 | 100.0 % | 1/4 | 25.0 % | 100.0 % | 1/54 |")
                .contains("| 0.60 | 49/50 | 98.0 % | 3/4 | 75.0 % | 75.0 % | 4/54 |")
                .contains("| 0.90 | 50/50 | 100.0 % | 0/4 | 0.0 % | n/a | 0/54 |")
                .contains("TUNE answerable questions refused at the recommended threshold (ids): none")
                .contains("Alternative (earlier rule, not chosen): >= 95 % answerable recall would give 0.60.")
                .contains("xychart-beta");
    }

    @Test
    void theThresholdIsChosenOnTuneOnlyAndHoldoutIsReportedSeparately() {
        List<Measured> ms = new ArrayList<>(tuneFixture());
        // A far HOLDOUT answerable question must not move the TUNE choice; it shows up only in the HOLDOUT section.
        ms.add(m("H1", true, 0.851, false, GateCalibrationIT.HOLDOUT));
        ms.add(m("H2", true, 0.451, false, GateCalibrationIT.HOLDOUT));
        ms.add(m("HU", false, 0.701, false, GateCalibrationIT.HOLDOUT));

        List<Row> tune = GateCalibrationIT.sweep(ms, GateCalibrationIT.TUNE);
        assertThat(GateCalibrationIT.recommended(tune)).isEqualTo(0.80);
        Row holdout80 = at(GateCalibrationIT.sweep(ms, GateCalibrationIT.HOLDOUT), 0.80);
        assertThat(holdout80.answerablePassed()).isEqualTo(1);       // H1 (0.851) refused, H2 kept
        assertThat(holdout80.answerable()).isEqualTo(2);
        assertThat(holdout80.unanswerableRefused()).isZero();       // HU (0.701) let through

        String report = GateCalibrationIT.report(ms, tune, 0.80, List.of("A7"));
        assertThat(report).contains("Excluded (drift or -Dcalibration.exclude): A7")
                .contains("## HOLDOUT (not used to choose)")
                .contains("At 0.80: answerable recall 50.0 % (1/2), NOT_FOUND recall 0.0 % (0/1)")
                .contains("HOLDOUT answerable questions refused at the recommended threshold (ids): H1");
    }

    @Test
    void noRecommendationWhenNoThresholdKeepsEveryAnswerableQuestion() {
        List<Measured> ms = List.of(m("A1", true, 0.95, false), m("A2", true, 0.3, false));
        assertThat(GateCalibrationIT.recommended(GateCalibrationIT.sweep(ms))).isNull();
        assertThat(GateCalibrationIT.report(ms, GateCalibrationIT.sweep(ms), 0.8)).contains("keep the current value");
    }

    @Test
    void distributionUsesNearestRankAndSkipsMissingDistances() {
        Map<String, Double> d = GateCalibrationIT.distribution(java.util.Arrays.asList(0.5, null, 0.1, 0.3, 0.9, 0.7));
        assertThat(d).containsEntry("min", 0.1).containsEntry("p50", 0.5).containsEntry("max", 0.9);
        assertThat(GateCalibrationIT.distribution(List.of())).isEmpty();
    }

    @Test
    void driftExcludesOnlyAnswerableQuestionsWhoseExpectedFilesAreNotIndexed() {
        List<Question> qs = List.of(
                new Question("A1", "q1", true, "TUNE", "t", List.of("a.java")),
                new Question("A2", "q2", true, "TUNE", "t", List.of("a.java", "gone.java")),
                new Question("U1", "q3", false, "TUNE", "t", List.of("gone.java")),
                new Question("A3", "q4", true, "HOLDOUT", "t", List.of()));
        assertThat(GateCalibrationIT.drifted(qs, Set.of("a.java"))).containsExactly("A2");
    }

    @Test
    void theDatasetLoadsWithLabelsAndSplits() throws Exception {
        List<Question> qs = GateCalibrationIT.dataset();
        assertThat(qs).hasSize(50);
        assertThat(qs.stream().filter(Question::answerable)).hasSize(36);
        assertThat(qs).allMatch(q -> q.split().equals("TUNE") || q.split().equals("HOLDOUT"));
        assertThat(qs.stream().filter(Question::answerable)).allMatch(q -> !q.expectedFiles().isEmpty());
    }

    @Test
    void theExtraNotFoundQuestionsAreSeparateUnanswerableAndSplit() throws Exception {
        List<Question> extra = GateCalibrationIT.extraNotFound();
        assertThat(extra).hasSizeBetween(1, 20).noneMatch(Question::answerable);
        assertThat(extra.stream().filter(q -> q.split().equals("HOLDOUT"))).isNotEmpty();
        assertThat(extra.stream().filter(q -> q.split().equals("TUNE"))).isNotEmpty();
        Set<String> ids = new HashSet<>();
        GateCalibrationIT.dataset().forEach(q -> ids.add(q.id()));
        extra.forEach(q -> assertThat(ids.add(q.id())).as("unique id " + q.id()).isTrue());
    }
}
