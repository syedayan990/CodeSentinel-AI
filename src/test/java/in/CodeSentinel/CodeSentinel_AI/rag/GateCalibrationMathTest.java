package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.rag.GateCalibrationIT.Measured;
import in.CodeSentinel.CodeSentinel_AI.rag.GateCalibrationIT.Row;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Answer-policy fix issue 6: the calibration report's math, offline. No database, no embeddings; the live
 * {@link GateCalibrationIT} stays disabled by default.
 */
class GateCalibrationMathTest {

    /** A question let through when bypassed or when its distance is within the threshold (as the gate does). */
    private static Measured m(String id, boolean answerable, Double distance, boolean bypass) {
        Map<Double, Boolean> at = new LinkedHashMap<>();
        for (double t : GateCalibrationIT.THRESHOLDS) {
            at.put(t, bypass || (distance != null && distance <= t));
        }
        return new Measured(id, answerable, distance, at);
    }

    @Test
    void theLiveCalibrationIsOptInLikeTheBenchmark() {
        EnabledIfSystemProperty enabled = GateCalibrationIT.class.getAnnotation(EnabledIfSystemProperty.class);
        assertThat(enabled.named()).isEqualTo(RetrievalBenchmarkIT.OPT_IN);
        assertThat(enabled.matches()).isEqualTo("true");
        assertThat(GateCalibrationIT.THRESHOLDS).containsExactly(0.55, 0.60, 0.65, 0.70, 0.75, 0.80, 0.85);
    }

    @Test
    void recallPrecisionAndTheStrictestThresholdKeepingNinetyEightPercent() {
        List<Measured> ms = new ArrayList<>();
        for (int i = 0; i < 49; i++) {
            ms.add(m("A" + i, true, 0.40 + i * 0.004, false));      // answerable: 0.400 .. 0.592
        }
        ms.add(m("A49", true, 0.78, false));                        // one far answerable question
        ms.add(m("U1", false, 0.62, false));
        ms.add(m("U2", false, 0.72, false));
        ms.add(m("U3", false, 0.90, false));
        ms.add(m("U4", false, 0.95, true));                         // bypassed (e.g. a literal): always passes

        List<Row> rows = GateCalibrationIT.sweep(ms);
        Row at55 = rows.get(0);
        assertThat(at55.answerablePassed()).isEqualTo(38);          // 0.400..0.548 (i = 0..37)
        Row at60 = rows.get(1);
        assertThat(at60.answerablePassed()).isEqualTo(49);
        assertThat(at60.recall()).isEqualTo(49 / 50.0);
        assertThat(at60.unanswerableRefused()).isEqualTo(3);        // U1, U2, U3 refused; U4 bypassed
        assertThat(at60.precision()).isEqualTo(49 / 50.0);
        assertThat(GateCalibrationIT.recommended(rows)).isEqualTo(0.60);
        Row at85 = rows.get(6);
        assertThat(at85.recall()).isEqualTo(1.0);
        assertThat(at85.unanswerableRefused()).isEqualTo(1);        // only U3

        String report = GateCalibrationIT.report(ms, rows, 0.80);
        assertThat(report).contains("Set app.rag.max-distance to 0.60").contains("| 0.60 | 49/50 | 0.980 | 3/4 |")
                .contains("refused at the recommended threshold (ids): A49");
    }

    @Test
    void noRecommendationWhenNothingKeepsNinetyEightPercent() {
        List<Measured> ms = List.of(m("A1", true, 0.9, false), m("A2", true, 0.3, false));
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
    void theDatasetLoadsWithLabels() throws Exception {
        List<GateCalibrationIT.Question> qs = GateCalibrationIT.dataset();
        assertThat(qs).hasSize(50);
        assertThat(qs.stream().filter(GateCalibrationIT.Question::answerable)).hasSize(36);
    }
}
