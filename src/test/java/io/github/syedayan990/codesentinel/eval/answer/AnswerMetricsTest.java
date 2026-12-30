package io.github.syedayan990.codesentinel.eval.answer;

import io.github.syedayan990.codesentinel.eval.answer.metrics.AnswerMetrics;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnswerMetricsTest {

    private static final Set<String> REL = Set.of("A.java", "B.java");

    @Test
    void retrieval() {
        List<String> ranked = List.of("X.java", "B.java", "Y.java", "A.java");
        assertEquals(1.0, AnswerMetrics.hitAtK(ranked, REL, 2), 0);
        assertEquals(0.0, AnswerMetrics.hitAtK(ranked, REL, 1), 0);
        assertEquals(0.5, AnswerMetrics.recallAtK(ranked, REL, 3).getAsDouble(), 1e-9);
        assertEquals(1.0, AnswerMetrics.recallAtK(ranked, REL, 6).getAsDouble(), 1e-9);
        assertFalse(AnswerMetrics.recallAtK(ranked, Set.of(), 6).isPresent());
        assertEquals(0.5, AnswerMetrics.reciprocalRank(ranked, REL), 1e-9);
        assertEquals(0.0, AnswerMetrics.reciprocalRank(List.of(), REL), 0);
    }

    @Test
    void citations() {
        assertEquals(0.5, AnswerMetrics.citationPrecision(List.of("A.java", "Z.java", "A.java"), REL).getAsDouble(), 1e-9);
        assertFalse(AnswerMetrics.citationPrecision(List.of(), REL).isPresent());
        assertEquals(0.5, AnswerMetrics.citationCoverage(List.of("A.java"), REL).getAsDouble(), 1e-9);
        assertTrue(AnswerMetrics.mentionsAll("calls processFindForm()", List.of("PROCESSFINDFORM")));
        assertFalse(AnswerMetrics.mentionsAll(null, List.of("x")));
        assertTrue(AnswerMetrics.strictCorrect(true, List.of("B.java"), REL, true));
        assertFalse(AnswerMetrics.strictCorrect(true, List.of("Z.java"), REL, true));
        assertFalse(AnswerMetrics.strictCorrect(false, List.of("B.java"), REL, true));
    }

    @Test
    void questionLevelAggregation() {
        assertTrue(AnswerMetrics.questionPasses(Arrays.asList(true, true, false)));
        assertFalse(AnswerMetrics.questionPasses(Arrays.asList(true, false, false)));
        assertFalse(AnswerMetrics.questionPasses(Arrays.asList(true, false)));
        assertTrue(AnswerMetrics.consistent(Arrays.asList(false, false, false)));
        assertFalse(AnswerMetrics.consistent(Arrays.asList(true, false, true)));
        assertEquals(2, AnswerMetrics.kOfN(Arrays.asList(true, null, true)));
        assertThrows(IllegalArgumentException.class, () -> AnswerMetrics.questionPasses(List.of()));
    }

    @Test
    void wilsonMatchesReferenceValues() {
        double[] half = AnswerMetrics.wilson95(5, 10);
        assertEquals(0.2366, half[0], 1e-4);
        assertEquals(0.7634, half[1], 1e-4);
        double[] zero = AnswerMetrics.wilson95(0, 10);
        assertEquals(0.0, zero[0], 1e-12);
        assertEquals(0.2775, zero[1], 1e-4);
        assertTrue(Double.isNaN(AnswerMetrics.wilson95(0, 0)[0]));
        assertThrows(IllegalArgumentException.class, () -> AnswerMetrics.wilson95(3, 2));
    }

    @Test
    void nearestRankPercentileIgnoresNulls() {
        List<Long> v = Arrays.asList(50L, 10L, null, 40L, 20L, 30L, 60L, 70L, 80L, 90L, 100L);
        assertEquals(Long.valueOf(50L), AnswerMetrics.percentile(v, 50));
        assertEquals(Long.valueOf(100L), AnswerMetrics.percentile(v, 95));
        assertNull(AnswerMetrics.percentile(Arrays.asList((Long) null), 50));
        assertEquals(Long.valueOf(7L), AnswerMetrics.percentile(List.of(7L), 95));
    }
}
