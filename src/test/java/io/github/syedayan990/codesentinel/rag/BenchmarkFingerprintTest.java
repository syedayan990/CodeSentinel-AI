package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.rag.RetrievalBenchmarkIT.Split;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Offline proof that the benchmark fingerprint covers the evaluation code, and that a frozen
 * HOLDOUT run is refused after any covered change. Reads the real source files; no database.
 */
class BenchmarkFingerprintTest {

    private static final String EVALUATOR = "src/test/java/io/github/syedayan990/codesentinel/rag/BenchmarkEvaluator.java";
    private static final String BENCHMARK = "src/test/java/io/github/syedayan990/codesentinel/rag/RetrievalBenchmarkIT.java";

    private Map<String, String> sources;
    private String frozen;

    private String fp(Map<String, String> src, String gate, String evaluatorVersion, String dataset,
                      String sha, String embedding, String rag) {
        return BenchmarkFingerprint.compute(src, gate, evaluatorVersion, dataset, sha, embedding, rag);
    }

    private String baseline(Map<String, String> src) {
        return fp(src, NotFoundGate.parametersDescription(), BenchmarkEvaluator.VERSION,
                RetrievalBenchmarkIT.datasetDescription(), "4d358a775923f5b5f0a1ab639bde69ad4b283f83",
                "text-embedding-3-small/1536", "RagProperties[...]");
    }

    @BeforeEach
    void setUp() throws Exception {
        sources = BenchmarkFingerprint.readSources();
        frozen = baseline(sources);
    }

    @Test
    void fingerprintCoversTheEvaluatorTheBenchmarkAndTheGateSources() {
        assertThat(BenchmarkFingerprint.SOURCES).contains(EVALUATOR, BENCHMARK,
                "src/test/java/io/github/syedayan990/codesentinel/rag/BenchmarkFingerprint.java",
                "src/main/java/io/github/syedayan990/codesentinel/rag/NotFoundGate.java",
                "src/main/java/io/github/syedayan990/codesentinel/rag/QueryTerms.java",
                "src/main/java/io/github/syedayan990/codesentinel/rag/HybridRetriever.java");
        assertThat(sources).hasSize(BenchmarkFingerprint.SOURCES.size()).allSatisfy((path, text) -> assertThat(text).isNotBlank());
        assertThat(sources.get(EVALUATOR)).contains("class Ranking", "class GateTally", "forSplit", "MRR_CUTOFF");
        assertThat(baseline(sources)).isEqualTo(frozen);           // deterministic
    }

    @Test
    void changingTheEvaluatorSourceInvalidatesHoldout() {
        Map<String, String> changed = new LinkedHashMap<>(sources);
        changed.put(EVALUATOR, sources.get(EVALUATOR).replace(
                "Math.min(1.0, (double) K_VALUES[k] / relevant.size())", "1.0"));   // e.g. a different Recall ceiling
        assertThat(changed.get(EVALUATOR)).isNotEqualTo(sources.get(EVALUATOR));

        String current = baseline(changed);

        assertThat(current).isNotEqualTo(frozen);
        assertThatThrownBy(() -> BenchmarkFingerprint.requireFrozen(Split.HOLDOUT, frozen, current))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("HOLDOUT refused");
    }

    @Test
    void changingTheEvaluatorVersionInvalidatesHoldout() {
        String current = fp(sources, NotFoundGate.parametersDescription(), BenchmarkEvaluator.VERSION + "-changed",
                RetrievalBenchmarkIT.datasetDescription(), "4d358a775923f5b5f0a1ab639bde69ad4b283f83",
                "text-embedding-3-small/1536", "RagProperties[...]");
        assertThat(current).isNotEqualTo(frozen);
        assertThatThrownBy(() -> BenchmarkFingerprint.requireFrozen(Split.HOLDOUT, frozen, current))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void changingSplitEvaluationOrAnyOtherInputInvalidatesHoldout() {
        Map<String, String> benchmarkEdit = new LinkedHashMap<>(sources);
        benchmarkEdit.put(BENCHMARK, sources.get(BENCHMARK) + "\n// split evaluation changed\n");
        String sha = "4d358a775923f5b5f0a1ab639bde69ad4b283f83";
        String emb = "text-embedding-3-small/1536";
        String rag = "RagProperties[...]";
        String gate = NotFoundGate.parametersDescription();
        String ver = BenchmarkEvaluator.VERSION;
        String data = RetrievalBenchmarkIT.datasetDescription();

        for (String changed : List.of(
                fp(benchmarkEdit, gate, ver, data, sha, emb, rag),                       // benchmark / split code
                fp(sources, gate + "|specificMax=0.2", ver, data, sha, emb, rag),          // gate parameter
                fp(sources, gate, ver, data.replaceFirst("TUNE", "HOLDOUT"), sha, emb, rag), // split assignment
                fp(sources, gate, ver, data, "87aaa55119a413209f6863140f9d123dc1a082ff", emb, rag), // commit
                fp(sources, gate, ver, data, sha, "text-embedding-3-large/3072", rag),     // embedding model
                fp(sources, gate, ver, data, sha, emb, "RagProperties[maxDistance=0.7]"))) {   // app.rag.*
            assertThat(changed).isNotEqualTo(frozen);
            assertThatThrownBy(() -> BenchmarkFingerprint.requireFrozen(Split.HOLDOUT, frozen, changed))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void holdoutRunsOnlyWithTheMatchingFrozenFingerprintAndTuneAlwaysRuns() {
        assertThatCode(() -> BenchmarkFingerprint.requireFrozen(Split.HOLDOUT, frozen, frozen)).doesNotThrowAnyException();
        assertThatThrownBy(() -> BenchmarkFingerprint.requireFrozen(Split.HOLDOUT, null, frozen))
                .hasMessageContaining("needs -Dbenchmark.frozenFingerprint");
        assertThatThrownBy(() -> BenchmarkFingerprint.requireFrozen(Split.HOLDOUT, " ", frozen))
                .hasMessageContaining("needs -Dbenchmark.frozenFingerprint");
        assertThatCode(() -> BenchmarkFingerprint.requireFrozen(Split.TUNE, null, "anything")).doesNotThrowAnyException();
    }

    @Test
    void evaluatorArithmeticIsPinned() {
        BenchmarkEvaluator.Ranking r = new BenchmarkEvaluator.Ranking("t");
        r.add(Set.of("A", "B"), List.of("X", "A", "Y", "B", "Z", "W"));   // first relevant at rank 2
        r.add(Set.of("C"), List.of("P", "Q", "R", "S", "T", "U"));          // miss
        assertThat(r.hitAt(0)).isEqualTo(0.0);
        assertThat(r.hitAt(1)).isEqualTo(0.5);
        assertThat(r.recallAt(2)).isEqualTo((1.0 + 0.0) / 2);
        assertThat(r.recallCeilingAt(0)).isEqualTo((0.5 + 1.0) / 2);
        assertThat(r.mrrAt6()).isEqualTo((0.5 + 0.0) / 2);

        BenchmarkEvaluator.GateTally g = new BenchmarkEvaluator.GateTally();
        g.positive("p1", new NotFoundGate.Decision(true, NotFoundGate.Reason.NO_STRONG_EVIDENCE), 0.9);
        g.positive("p2", new NotFoundGate.Decision(false, NotFoundGate.Reason.VECTOR), 0.4);
        g.negative(RetrievalBenchmarkIT.Kind.HARD_NEGATIVE, "n1", new NotFoundGate.Decision(false, NotFoundGate.Reason.VECTOR), 0.7);
        g.negative(RetrievalBenchmarkIT.Kind.GENERAL_NEGATIVE, "n2", new NotFoundGate.Decision(true, NotFoundGate.Reason.NO_STRONG_EVIDENCE), 0.85);
        assertThat(g.falseNotFound).hasSize(1);
        assertThat(g.falseFound.get(RetrievalBenchmarkIT.Kind.HARD_NEGATIVE)).hasSize(1);
        assertThat(g.falseFound).doesNotContainKey(RetrievalBenchmarkIT.Kind.GENERAL_NEGATIVE);
    }
}
