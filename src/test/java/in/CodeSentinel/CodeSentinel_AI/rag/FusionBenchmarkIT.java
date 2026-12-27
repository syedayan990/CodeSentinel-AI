package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.rag.CandidateFusion.Channels;
import in.CodeSentinel.CodeSentinel_AI.rag.CandidateFusion.IdentifierMatch;
import in.CodeSentinel.CodeSentinel_AI.rag.CandidateFusion.Scored;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OPT-IN offline fusion benchmark (Milestone 2). Replays {@link CandidateFusion}, the production fusion code, on the
 * channel lists recorded by {@code RetrievalBenchmarkIT#exportChannelSnapshotForOfflineFusion} (production SQL,
 * read-only, cached embeddings). No database, no embeddings, no model call.
 *
 * <pre>
 *   TUNE (all strategies; selects one by the fixed rule below):
 *     mvnw -o test -Dtest=FusionBenchmarkIT -Dsurefire.failIfNoSpecifiedTests=false -Dfusion.lab=TUNE
 *   HOLDOUT (only legacy, vector-only and the frozen default; run once):
 *     mvnw -o test -Dtest=FusionBenchmarkIT -Dsurefire.failIfNoSpecifiedTests=false -Dfusion.lab=HOLDOUT
 *          "-Dfusion.frozen=&lt;RagProperties.Fusion.DEFAULT.toString()&gt;"
 * </pre>
 *
 * <p>The TUNE grid and the selection rule are fixed here before any result is seen: highest TUNE MRR@6, then Hit@6,
 * then Recall@6, then fewest active mechanisms, then the larger keyword weight.
 */
@EnabledIfSystemProperty(named = "fusion.lab", matches = "TUNE|HOLDOUT")
class FusionBenchmarkIT {

    /** The real app.rag values from application.yml, exactly as the application binds them. */
    static final RagProperties PROPS = RetrievalBenchmarkIT.ragProperties();
    static final int RRF_K = PROPS.rrfK();
    static final int FINAL_TOP_K = PROPS.finalTopK();

    /** Every combination; decided before running. */
    static List<RagProperties.Fusion> grid() {
        List<RagProperties.Fusion> out = new ArrayList<>();
        for (double w : new double[]{1.0, 0.5, 0.25, 0.0}) {
            for (boolean gate : new boolean[]{false, true}) {
                if (w == 0.0 && gate) {
                    continue;   // identical to w = 0 without the gate
                }
                for (int cap : new int[]{0, 2}) {
                    for (boolean drop : new boolean[]{false, true}) {
                        out.add(new RagProperties.Fusion(w, gate, cap, drop));
                    }
                }
            }
        }
        return out;
    }

    static int mechanisms(RagProperties.Fusion f) {
        return (f.keywordWeight() < 1.0 ? 1 : 0) + (f.keywordRequiresVector() ? 1 : 0)
                + (f.maxChunksPerFile() > 0 ? 1 : 0) + (f.dropRedundantTypeOverview() ? 1 : 0);
    }

    // ------------------------------------------------------------------ snapshot

    record SnapItem(String question, String split, String kind, Set<String> relevant, boolean excluded,
                    Channels channels, List<String> productionFused, boolean gateNotFound, boolean identifierQuestion) {
    }

    @SuppressWarnings("unchecked")
    static List<SnapItem> load() throws Exception {
        Assumptions.assumeTrue(Files.exists(RetrievalBenchmarkIT.SNAPSHOT),
                "No channel snapshot at " + RetrievalBenchmarkIT.SNAPSHOT.toAbsolutePath()
                        + ": run RetrievalBenchmarkIT with -Dbenchmark.exportChannels=true first.");
        Map<String, Object> file = JsonMapper.builder().build().readValue(RetrievalBenchmarkIT.SNAPSHOT.toFile(), Map.class);
        assertThat(file.get("format")).isEqualTo(RetrievalBenchmarkIT.SNAPSHOT_FORMAT);
        assertThat(file.get("exportFusion")).as("the snapshot's production lists must come from the legacy fusion")
                .isEqualTo(RagProperties.Fusion.LEGACY.toString());
        Map<String, Long> ids = new HashMap<>();
        List<SnapItem> out = new ArrayList<>();
        for (Map<String, Object> m : (List<Map<String, Object>>) file.get("items")) {
            boolean excluded = Boolean.TRUE.equals(m.get("excluded"));
            Channels ch = null;
            List<String> fused = List.of();
            if (!excluded) {
                ch = new Channels(scored((List<Map<String, Object>>) m.get("vector"), ids),
                        scored((List<Map<String, Object>>) m.get("keyword"), ids),
                        identifiers((List<Map<String, Object>>) m.get("identifier"), ids));
                fused = (List<String>) m.get("productionFused");
            }
            out.add(new SnapItem((String) m.get("question"), (String) m.get("split"), (String) m.get("kind"),
                    new LinkedHashSet<>((List<String>) m.get("relevant")), excluded, ch, fused,
                    Boolean.TRUE.equals(m.get("gateNotFound")), ch != null && !ch.identifier().isEmpty()));
        }
        return out;
    }

    private static RetrievedChunk chunk(Map<String, Object> c, Map<String, Long> ids) {
        String key = (String) c.get("key");
        long id = ids.computeIfAbsent(key, k -> (long) ids.size() + 1);
        return new RetrievedChunk(id, (String) c.get("path"), (String) c.get("symbol"), (String) c.get("type"),
                ((Number) c.get("start")).intValue(), ((Number) c.get("end")).intValue(), "", "");
    }

    private static List<Scored> scored(List<Map<String, Object>> list, Map<String, Long> ids) {
        return list.stream().map(c -> new Scored(chunk(c, ids), ((Number) c.get("score")).doubleValue())).toList();
    }

    private static List<IdentifierMatch> identifiers(List<Map<String, Object>> list, Map<String, Long> ids) {
        return list.stream().map(c -> new IdentifierMatch(chunk(c, ids), (String) c.get("ident"),
                ((Number) c.get("matchRank")).intValue())).toList();
    }

    static String key(RetrievedChunk c) {
        return c.filePath() + ":" + c.startLine() + "-" + c.endLine() + ":" + c.chunkType() + ":" + c.symbolName();
    }

    // ------------------------------------------------------------------ evaluation

    record Result(String name, RagProperties.Fusion fusion, BenchmarkEvaluator.Ranking all,
                  BenchmarkEvaluator.Ranking identifierQs, BenchmarkEvaluator.Ranking semanticQs,
                  double meanDuplicates, double meanMaxFileShare, double negWeakPerQuestion) {
    }

    static Result evaluate(String name, RagProperties.Fusion fusion, List<SnapItem> items) {
        BenchmarkEvaluator.Ranking all = new BenchmarkEvaluator.Ranking(name);
        BenchmarkEvaluator.Ranking ident = new BenchmarkEvaluator.Ranking(name + " [identifier questions]");
        BenchmarkEvaluator.Ranking sem = new BenchmarkEvaluator.Ranking(name + " [other questions]");
        double dup = 0;
        double share = 0;
        int positives = 0;
        double weak = 0;
        int negatives = 0;
        for (SnapItem it : items) {
            List<RetrievedChunk> top = fusion == null
                    ? it.channels().vector().stream().map(Scored::chunk).toList()           // benchmark "vector"
                    : CandidateFusion.fuse(it.channels(), RRF_K, FINAL_TOP_K, fusion).chunks().stream()
                    .map(ScoredChunk::chunk).toList();
            List<String> symbols = top.stream().map(RetrievedChunk::symbolName).toList();
            List<RetrievedChunk> six = top.subList(0, Math.min(FINAL_TOP_K, top.size()));
            if ("POSITIVE".equals(it.kind())) {
                all.add(it.relevant(), symbols);
                (it.identifierQuestion() ? ident : sem).add(it.relevant(), symbols);
                positives++;
                Set<String> seen = new HashSet<>();
                Map<String, Integer> perFile = new HashMap<>();
                for (RetrievedChunk c : six) {
                    if (!seen.add(c.filePath() + "#" + c.symbolName())) {
                        dup++;
                    }
                    perFile.merge(c.filePath(), 1, Integer::sum);
                }
                share += six.isEmpty() ? 0 : (double) perFile.values().stream().max(Integer::compare).orElse(0) / six.size();
            } else {
                // chunks in the final list that only the keyword channel supported (no vector or identifier support)
                Set<Long> supported = new HashSet<>();
                it.channels().vector().forEach(h -> supported.add(h.chunk().id()));
                it.channels().identifier().forEach(h -> supported.add(h.chunk().id()));
                weak += six.stream().filter(c -> !supported.contains(c.id())).count();
                negatives++;
            }
        }
        return new Result(name, fusion, all, ident, sem, positives == 0 ? 0 : dup / positives,
                positives == 0 ? 0 : share / positives, negatives == 0 ? 0 : weak / negatives);
    }

    static String row(Result r) {
        return String.format(Locale.ROOT, "%-58s Hit@1=%.3f Hit@3=%.3f Hit@6=%.3f R@6=%.3f MRR@6=%.3f | ident MRR=%.3f (n=%d) other MRR=%.3f (n=%d) | dup/q=%.2f maxFileShare=%.2f negWeak/q=%.2f",
                r.name(), r.all().hitAt(0), r.all().hitAt(1), r.all().hitAt(2), r.all().recallAt(2), r.all().mrrAt6(),
                r.identifierQs().n == 0 ? 0 : r.identifierQs().mrrAt6(), r.identifierQs().n,
                r.semanticQs().n == 0 ? 0 : r.semanticQs().mrrAt6(), r.semanticQs().n,
                r.meanDuplicates(), r.meanMaxFileShare(), r.negWeakPerQuestion());
    }

    static String label(RagProperties.Fusion f) {
        return String.format(Locale.ROOT, "w=%.2f gate=%s cap=%d dropOverview=%s",
                f.keywordWeight(), f.keywordRequiresVector(), f.maxChunksPerFile(), f.dropRedundantTypeOverview());
    }

    // ------------------------------------------------------------------ runs

    @Test
    void run() throws Exception {
        String split = System.getProperty("fusion.lab");
        List<SnapItem> snapshot = load();

        // 1. the replay IS production: legacy fusion reproduces the exported production lists exactly (both splits)
        int checked = 0;
        for (SnapItem it : snapshot) {
            if (it.excluded()) {
                continue;
            }
            List<String> replay = CandidateFusion.fuse(it.channels(), RRF_K, FINAL_TOP_K, RagProperties.Fusion.LEGACY)
                    .chunks().stream().map(c -> key(c.chunk())).toList();
            assertThat(replay).as("legacy replay of: %s", it.question()).isEqualTo(it.productionFused());
            checked++;
        }

        List<SnapItem> items = snapshot.stream().filter(i -> !i.excluded() && i.split().equals(split)).toList();
        StringBuilder report = new StringBuilder();
        report.append(String.format(Locale.ROOT, "Fusion benchmark split=%s positives=%d negatives=%d (replay verified on %d items)%n",
                split, items.stream().filter(i -> i.kind().equals("POSITIVE")).count(),
                items.stream().filter(i -> !i.kind().equals("POSITIVE")).count(), checked));

        // 2. gate decisions cannot change: no strategy empties a list that legacy filled (vector is never empty here)
        for (SnapItem it : items) {
            assertThat(it.channels().vector()).as("vector channel of %s", it.question()).isNotEmpty();
        }

        Result legacy = evaluate("legacy (equal-weight RRF)", RagProperties.Fusion.LEGACY, items);
        Result vector = evaluate("vector-only (benchmark definition)", null, items);
        report.append(row(legacy)).append('\n').append(row(vector)).append('\n');

        if ("TUNE".equals(split)) {
            List<Result> results = new ArrayList<>();
            for (RagProperties.Fusion f : grid()) {
                results.add(evaluate(label(f), f, items));
            }
            results.forEach(r -> report.append(row(r)).append('\n'));
            Result best = results.stream().sorted(Comparator
                            .comparingDouble((Result r) -> -r.all().mrrAt6())
                            .thenComparingDouble(r -> -r.all().hitAt(2))
                            .thenComparingDouble(r -> -r.all().recallAt(2))
                            .thenComparingInt(r -> mechanisms(r.fusion()))
                            .thenComparingDouble(r -> -r.fusion().keywordWeight()))
                    .findFirst().orElseThrow();
            report.append("SELECTED (fixed rule): ").append(label(best.fusion())).append("  ->  ")
                    .append(best.fusion()).append('\n');
        } else {
            String frozen = System.getProperty("fusion.frozen");
            assertThat(frozen).as("HOLDOUT needs -Dfusion.frozen equal to RagProperties.Fusion.DEFAULT")
                    .isEqualTo(RagProperties.Fusion.DEFAULT.toString());
            assertThat(RagProperties.Fusion.DEFAULT).as("freeze the selected strategy as the default first")
                    .isNotEqualTo(RagProperties.Fusion.LEGACY);
            report.append(row(evaluate("FROZEN DEFAULT " + label(RagProperties.Fusion.DEFAULT),
                    RagProperties.Fusion.DEFAULT, items))).append('\n');
        }
        System.out.println(report);
        Files.writeString(Path.of("target/fusion-benchmark-" + split.toLowerCase(Locale.ROOT) + ".txt"), report.toString());
    }
}
