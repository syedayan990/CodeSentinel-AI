package in.CodeSentinel.CodeSentinel_AI.eval.answer;

import in.CodeSentinel.CodeSentinel_AI.eval.answer.metrics.EvidenceMetrics;
import in.CodeSentinel.CodeSentinel_AI.eval.answer.metrics.EvidenceMetrics.HumanGrade;
import in.CodeSentinel.CodeSentinel_AI.eval.answer.metrics.EvidenceMetrics.Span;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/** Milestone 1: line-range retrieval metrics and human-graded answer metrics (synthetic spans only). */
class EvidenceMetricsTest {

    private static Span s(String path, int start, int end) {
        return new Span(path, start, end);
    }

    private static final List<Span> REQUIRED = List.of(s("a/Auth.java", 10, 30), s("a/Jwt.java", 5, 9));

    @Test
    void overlapIsSameFileAndIntersectingLines() {
        assertThat(s("a/Auth.java", 25, 40).overlaps(s("a/Auth.java", 10, 30))).isTrue();
        assertThat(s("a/Auth.java", 31, 40).overlaps(s("a/Auth.java", 10, 30))).isFalse();     // adjacent, no overlap
        assertThat(s("b/Auth.java", 10, 30).overlaps(s("a/Auth.java", 10, 30))).isFalse();     // other file
        assertThatThrownBy(() -> s("x", 0, 3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> s("x", 5, 4)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void hitRecallAndMrrUseRequiredEvidenceByLineRange() {
        List<Span> ranked = List.of(s("a/Other.java", 1, 9), s("a/Auth.java", 28, 50), s("a/Auth.java", 100, 120),
                s("a/Jwt.java", 1, 6));
        assertThat(EvidenceMetrics.hitAtK(ranked, REQUIRED, 1)).isFalse();
        assertThat(EvidenceMetrics.hitAtK(ranked, REQUIRED, 3)).isTrue();
        assertThat(EvidenceMetrics.recallAtK(ranked, REQUIRED, 3)).hasValue(0.5);
        assertThat(EvidenceMetrics.recallAtK(ranked, REQUIRED, 6)).hasValue(1.0);
        assertThat(EvidenceMetrics.reciprocalRank(ranked, REQUIRED)).isEqualTo(0.5);
        assertThat(EvidenceMetrics.reciprocalRank(List.of(s("z/Z.java", 1, 2)), REQUIRED)).isZero();
        // same file but the wrong method does not count
        assertThat(EvidenceMetrics.hitAtK(List.of(s("a/Auth.java", 200, 220)), REQUIRED, 6)).isFalse();
        assertThat(EvidenceMetrics.recallAtK(ranked, List.of(), 6)).isEmpty();
    }

    @Test
    void notFoundIsCorrectOnlyWhenItMatchesAnswerability() {
        assertThat(EvidenceMetrics.correctNotFound(false, true)).isTrue();
        assertThat(EvidenceMetrics.correctNotFound(false, false)).isFalse();    // a negative that was "found"
        assertThat(EvidenceMetrics.correctNotFound(true, true)).isFalse();      // a false NOT_FOUND
        assertThat(EvidenceMetrics.correctNotFound(true, false)).isTrue();
    }

    @Test
    void channelContributionShowsWhatEachChannelFoundAndWhatOnlyItFound() {
        Map<String, List<Span>> channels = new LinkedHashMap<>();
        channels.put("VECTOR", List.of(s("a/Auth.java", 12, 20)));
        channels.put("KEYWORD", List.of(s("a/Auth.java", 12, 20), s("a/Jwt.java", 5, 9)));
        channels.put("IDENTIFIER", List.of());

        var c = EvidenceMetrics.channelContribution(channels, REQUIRED);

        assertThat(c.get("VECTOR").requiredRecall()).isEqualTo(0.5);
        assertThat(c.get("VECTOR").requiredOnlyThisChannel()).isZero();
        assertThat(c.get("KEYWORD").requiredRecall()).isEqualTo(1.0);
        assertThat(c.get("KEYWORD").requiredOnlyThisChannel()).isEqualTo(1);
        assertThat(c.get("IDENTIFIER").requiredRecall()).isZero();
    }

    @Test
    void concentrationCountsDuplicatesAndTheLargestFileShare() {
        var c = EvidenceMetrics.concentration(List.of(s("a/A.java", 1, 20), s("a/A.java", 15, 30), s("a/A.java", 40, 50),
                s("a/B.java", 1, 5), s("a/A.java", 60, 70), s("a/C.java", 1, 2)));
        assertThat(c.duplicates()).isEqualTo(1);              // 15-30 overlaps 1-20
        assertThat(c.distinctFiles()).isEqualTo(3);
        assertThat(c.maxFileShare()).isCloseTo(4.0 / 6, within(1e-9));
        assertThat(EvidenceMetrics.concentration(List.of()).maxFileShare()).isZero();
    }

    @Test
    void citationPrecisionAndCoverageAtLineLevel() {
        List<Span> acceptable = List.of(s("a/Config.java", 1, 40));
        List<Span> cited = List.of(s("a/Auth.java", 20, 22), s("a/Config.java", 3, 4), s("a/Unrelated.java", 1, 2));
        assertThat(EvidenceMetrics.citationPrecision(cited, REQUIRED, acceptable)).hasValue(2.0 / 3);
        assertThat(EvidenceMetrics.citationCoverage(cited, REQUIRED)).hasValue(0.5);
        assertThat(EvidenceMetrics.citationPrecision(List.of(), REQUIRED, acceptable)).isEmpty();
    }

    @Test
    void humanGradedAnswerMetricsDoNotRewardLength() {
        // concise: 3 claims, all correct and supported, 3 of 4 expected facts
        HumanGrade concise = new HumanGrade(true, false, 3, 0, 0, 4, 3);
        // same facts padded with 5 extra claims the evidence does not support (2 of them wrong)
        HumanGrade padded = new HumanGrade(true, false, 8, 2, 5, 4, 3);

        var c = EvidenceMetrics.summarize(List.of(concise));
        var p = EvidenceMetrics.summarize(List.of(padded));

        assertThat(p.completeness()).isEqualTo(c.completeness());                // no credit for length
        assertThat(p.unsupportedClaimRate().getAsDouble()).isGreaterThan(c.unsupportedClaimRate().getAsDouble());
        assertThat(p.factualCorrectness().getAsDouble()).isLessThan(c.factualCorrectness().getAsDouble());
        assertThat(c.factualCorrectness()).hasValue(1.0);
        assertThat(c.completeness()).hasValue(0.75);
    }

    @Test
    void notFoundAnswersAreScoredOnlyOnTheDecision() {
        var s = EvidenceMetrics.summarize(List.of(
                new HumanGrade(false, true, 0, 0, 0, 0, 0),         // correct refusal
                new HumanGrade(false, false, 2, 2, 2, 0, 0),        // hallucinated an answer to a negative
                new HumanGrade(true, true, 0, 0, 0, 3, 0)));        // false NOT_FOUND
        assertThat(s.correctNotFoundAnswerRate().getAsDouble()).isCloseTo(1.0 / 3, within(1e-9));
        assertThat(s.unsupportedClaimRate()).hasValue(1.0);          // only the hallucinated answer has claims
        assertThat(s.completeness()).hasValue(0.0);                  // the false NOT_FOUND covered nothing
        assertThat(s.graded()).isEqualTo(3);
    }

    @Test
    void inconsistentGradesAreRejected() {
        assertThatThrownBy(() -> new HumanGrade(true, false, 2, 3, 0, 1, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HumanGrade(true, false, 2, 0, 0, 1, 2)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HumanGrade(true, false, -1, 0, 0, 1, 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
