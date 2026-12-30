package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.rag.RetrievalBenchmarkIT.Item;
import io.github.syedayan990.codesentinel.rag.RetrievalBenchmarkIT.Kind;
import io.github.syedayan990.codesentinel.rag.RetrievalBenchmarkIT.Split;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Metric and gate-outcome calculations of the retrieval benchmark. Kept in its own source
 * file so it is hashed into the benchmark fingerprint ({@link BenchmarkFingerprint}): any
 * change to Hit@K, Recall@K, the Recall ceiling, MRR@6, the gate false-NOT_FOUND /
 * false-FOUND tallies or split selection invalidates a frozen HOLDOUT run.
 * Bump {@link #VERSION} when the meaning of a reported number changes.
 */
final class BenchmarkEvaluator {

    static final String VERSION = "evaluator-v1";
    static final int[] K_VALUES = {1, 3, 6};
    static final int MRR_CUTOFF = 6;

    private BenchmarkEvaluator() {
    }

    /** Items of exactly one split; the other split is never evaluated in the same run. */
    static List<Item> forSplit(List<Item> all, Split split) {
        return all.stream().filter(i -> i.split() == split).toList();
    }

    /** Accumulates Hit@K, Recall@K (and its ceiling) and MRR@6 for one retrieval mode. */
    static final class Ranking {
        final String mode;
        int n;
        final double[] hit = new double[K_VALUES.length];
        final double[] recall = new double[K_VALUES.length];
        final double[] ceiling = new double[K_VALUES.length];
        double mrr;

        Ranking(String mode) {
            this.mode = mode;
        }

        void add(Set<String> relevant, List<String> ranked) {
            n++;
            int first = 0;
            for (int i = 0; i < Math.min(MRR_CUTOFF, ranked.size()); i++) {
                if (relevant.contains(ranked.get(i))) {
                    first = i + 1;
                    break;
                }
            }
            mrr += first == 0 ? 0 : 1.0 / first;
            for (int k = 0; k < K_VALUES.length; k++) {
                List<String> top = ranked.subList(0, Math.min(K_VALUES[k], ranked.size()));
                long found = relevant.stream().filter(top::contains).count();
                hit[k] += found > 0 ? 1 : 0;
                recall[k] += (double) found / relevant.size();
                ceiling[k] += Math.min(1.0, (double) K_VALUES[k] / relevant.size());
            }
        }

        double hitAt(int kIndex) {
            return hit[kIndex] / n;
        }

        double recallAt(int kIndex) {
            return recall[kIndex] / n;
        }

        double recallCeilingAt(int kIndex) {
            return ceiling[kIndex] / n;
        }

        double mrrAt6() {
            return mrr / n;
        }

        String line() {
            StringBuilder sb = new StringBuilder(String.format("  %-8s", mode));
            for (int k = 0; k < K_VALUES.length; k++) {
                sb.append(String.format(Locale.ROOT, " Hit@%d=%.3f", K_VALUES[k], hitAt(k)));
            }
            for (int k = 0; k < K_VALUES.length; k++) {
                sb.append(String.format(Locale.ROOT, " Recall@%d=%.3f (ceiling %.3f, normalised %.3f)",
                        K_VALUES[k], recallAt(k), recallCeilingAt(k), recall[k] / ceiling[k]));
            }
            sb.append(String.format(Locale.ROOT, " MRR@6=%.3f", mrrAt6()));
            return sb.toString();
        }
    }

    /** Gate outcomes: false NOT_FOUND on positives, false FOUND on negatives (per kind). */
    static final class GateTally {
        int positives;
        final List<String> falseNotFound = new ArrayList<>();
        final Map<Kind, Integer> negatives = new LinkedHashMap<>();
        final Map<Kind, List<String>> falseFound = new LinkedHashMap<>();
        final List<Double> positiveDistances = new ArrayList<>();
        final List<Double> negativeDistances = new ArrayList<>();

        void positive(String question, NotFoundGate.Decision decision, Double bestDistance) {
            positives++;
            positiveDistances.add(bestDistance);
            if (decision.notFound()) {
                falseNotFound.add(decision.reason() + " :: " + question);
            }
        }

        void negative(Kind kind, String question, NotFoundGate.Decision decision, Double bestDistance) {
            negatives.merge(kind, 1, Integer::sum);
            negativeDistances.add(bestDistance);
            if (!decision.notFound()) {
                falseFound.computeIfAbsent(kind, k -> new ArrayList<>()).add(decision.reason()
                        + String.format(Locale.ROOT, " best=%s", bestDistance) + " :: " + question);
            }
        }

        void appendTo(StringBuilder report) {
            report.append(String.format(Locale.ROOT, "Gate: false NOT_FOUND on positives = %d/%d%n",
                    falseNotFound.size(), positives));
            falseNotFound.forEach(s -> report.append("    ").append(s).append('\n'));
            for (Kind k : List.of(Kind.GENERAL_NEGATIVE, Kind.HARD_NEGATIVE)) {
                List<String> ff = falseFound.getOrDefault(k, List.of());
                report.append(String.format(Locale.ROOT, "Gate: false FOUND on %s = %d/%d%n",
                        k, ff.size(), negatives.getOrDefault(k, 0)));
                ff.forEach(s -> report.append("    ").append(s).append('\n'));
            }
            report.append("Best distance: positives ").append(stats(positiveDistances))
                    .append(" | negatives ").append(stats(negativeDistances)).append('\n');
        }
    }

    static double median(List<Double> values) {
        List<Double> s = values.stream().sorted().toList();
        return s.isEmpty() ? Double.NaN : s.size() % 2 == 1 ? s.get(s.size() / 2)
                : (s.get(s.size() / 2 - 1) + s.get(s.size() / 2)) / 2;
    }

    static String stats(List<Double> d) {
        return d.isEmpty() ? "n=0" : String.format(Locale.ROOT, "n=%d min=%.3f median=%.3f max=%.3f", d.size(),
                d.stream().mapToDouble(x -> x).min().orElse(0), median(d), d.stream().mapToDouble(x -> x).max().orElse(0));
    }
}
