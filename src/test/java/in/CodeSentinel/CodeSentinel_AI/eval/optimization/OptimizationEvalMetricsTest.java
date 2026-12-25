package in.CodeSentinel.CodeSentinel_AI.eval.optimization;

import in.CodeSentinel.CodeSentinel_AI.optimize.QuestionKey;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Part 10: the evaluation metrics and the workload file, offline (no network, no model). */
class OptimizationEvalMetricsTest {

    private static OptimizationEvalMetrics.Row row(String phase, int http, String by, boolean found, boolean grounded,
                                                   boolean cited, Boolean answerable) {
        return new OptimizationEvalMetrics.Row(phase, "x", http, by, "llm".equals(by), "m", 100, 20, 50, 60, found,
                grounded, cited, answerable);
    }

    @Test
    void correctnessNeedsFoundGroundedAndTheExpectedCitationAndErrorsAreFailures() {
        assertThat(row("COLD", 200, "llm", true, true, true, true).correct()).isTrue();
        assertThat(row("COLD", 200, "llm", true, false, true, true).correct()).as("ungrounded").isFalse();
        assertThat(row("COLD", 200, "llm", true, true, false, true).correct()).as("wrong file").isFalse();
        assertThat(row("COLD", 200, "llm", false, false, false, false).correct()).as("unanswerable, not found").isTrue();
        assertThat(row("COLD", 200, "llm", true, true, true, false).correct()).as("answered the unanswerable").isFalse();
        assertThat(row("COLD", 503, null, false, false, false, true).correct()).as("errors count").isFalse();
        assertThat(row("GUARD", 200, "llm", true, true, true, null).correct()).isNull();
    }

    @Test
    void anyCacheAnswerToAGuardQuestionIsAFalseHit() {
        assertThat(row("GUARD", 200, "semantic_cache", true, true, true, null).falseHit()).isTrue();
        assertThat(row("GUARD", 200, "cache", true, true, true, null).falseHit()).isTrue();
        assertThat(row("GUARD", 200, "llm", true, true, true, null).falseHit()).isFalse();
        assertThat(row("GUARD-PRIMER", 200, "cache", true, true, true, null).falseHit()).isFalse();
        assertThat(row("PARAPHRASE", 200, "semantic_cache", true, true, true, true).falseHit()).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void summariesCountErrorsRoutesAndCostAndTheComparisonFlagsRegressions() {
        JsonNode pricing = JsonMapper.builder().build().readTree(
                "{\"models\":{\"m\":{\"inputPerMillion\":1.0,\"outputPerMillion\":10.0}}}");
        List<OptimizationEvalMetrics.Row> baseline = List.of(row("COLD", 200, "llm", true, true, true, true),
                row("COLD", 200, "llm", true, true, true, true));
        Map<String, Object> b = OptimizationEvalMetrics.summarize("baseline", baseline, pricing);
        Map<String, Object> cold = (Map<String, Object>) ((Map<String, Object>) b.get("phases")).get("COLD");
        assertThat(cold.get("correctRate")).isEqualTo(1.0);
        assertThat(cold.get("estimatedUsd")).isEqualTo(0.0006);          // 2 x (100 in at $1/M + 20 out at $10/M)
        assertThat(cold.get("errors")).isEqualTo(0L);

        List<OptimizationEvalMetrics.Row> after = List.of(row("COLD", 200, "llm", true, true, true, true),
                row("COLD", 503, null, false, false, false, true), row("GUARD", 200, "semantic_cache", true, true,
                        true, null));
        Map<String, Object> a = OptimizationEvalMetrics.summarize("after", after, pricing);
        assertThat(OptimizationEvalMetrics.regressions(b, a)).anyMatch(r -> r.startsWith("COLD: error rate"))
                .anyMatch(r -> r.startsWith("COLD: correct rate")).anyMatch(r -> r.contains("false cache hit"));
        assertThat(OptimizationEvalMetrics.regressions(b, b)).isEmpty();

        // an unpriced model is never guessed
        assertThat(OptimizationEvalMetrics.cost(List.of(new OptimizationEvalMetrics.Row("COLD", "x", 200, "llm", true,
                "unknown-model", 10, 10, 1, 1, true, true, true, true)), pricing)).isNull();
    }

    @Test
    void theWorkloadIsValidAndEveryGuardQuestionDiffersFromItsPrimerInItsGuard() throws Exception {
        Path workload = Path.of("eval/answer/optimization-workload-v1.json");
        List<OptimizationEvalIT.Item> items = OptimizationEvalIT.workload(workload, Integer.MAX_VALUE);
        assertThat(items).extracting(OptimizationEvalIT.Item::phase)
                .contains("COLD", "REPEAT", "PARAPHRASE", "SYMBOL", "GUARD");

        JsonMapper json = JsonMapper.builder().build();
        JsonNode w = json.readTree(Files.readString(workload));
        JsonNode d = json.readTree(Files.readString(Path.of("eval/answer/dataset-v1.json")));
        Set<String> ids = new HashSet<>();
        d.path("questions").forEach(q -> ids.add(q.path("id").asString()));
        w.path("paraphrases").forEach(p -> assertThat(ids).contains(p.path("of").asString()));
        Set<String> guardIds = new HashSet<>();
        w.path("guardPairs").forEach(g -> guardIds.add(g.path("id").asString()));
        assertThat(guardIds).hasSizeGreaterThanOrEqualTo(8);
        for (int i = 0; i < items.size(); i++) {
            OptimizationEvalIT.Item item = items.get(i);
            if (item.phase().equals("GUARD") && !item.id().endsWith("-primer")) {
                String primer = items.get(i - 1).question();
                assertThat(QuestionKey.guardHash(item.question())).as(item.id())
                        .isNotEqualTo(QuestionKey.guardHash(primer));
            }
        }
    }
}
