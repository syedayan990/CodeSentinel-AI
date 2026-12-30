package io.github.syedayan990.codesentinel.eval.answer.metrics;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.OptionalDouble;
import java.util.Set;

/**
 * Pure metric functions for the answer-quality benchmark.
 *
 * Retrieval metrics (hitAtK, recallAtK, reciprocalRank) are here only as a fallback:
 * if BenchmarkEvaluator already exposes the same functions with the same definitions,
 * call those instead and delete these three (see PART6-GUIDE.md, step 6).
 *
 * Repetitions are never treated as independent questions: interval estimates are
 * computed over questions, using {@link #questionPasses(List)}.
 */
public final class AnswerMetrics {

    private AnswerMetrics() {
    }

    // ---------------------------------------------------------------- retrieval (fallback)

    /** 1.0 if any relevant path is in the first k ranked paths, else 0.0. */
    public static double hitAtK(List<String> rankedPaths, Set<String> relevant, int k) {
        for (String p : topK(rankedPaths, k)) {
            if (relevant.contains(p)) {
                return 1.0;
            }
        }
        return 0.0;
    }

    /** Share of relevant paths found in the first k ranked paths; empty for an empty relevant set. */
    public static OptionalDouble recallAtK(List<String> rankedPaths, Set<String> relevant, int k) {
        if (relevant.isEmpty()) {
            return OptionalDouble.empty();
        }
        List<String> top = topK(rankedPaths, k);
        long found = relevant.stream().filter(top::contains).count();
        return OptionalDouble.of((double) found / relevant.size());
    }

    /** 1 / rank of the first relevant path (1-based), 0 if none. */
    public static double reciprocalRank(List<String> rankedPaths, Set<String> relevant) {
        for (int i = 0; i < rankedPaths.size(); i++) {
            if (relevant.contains(rankedPaths.get(i))) {
                return 1.0 / (i + 1);
            }
        }
        return 0.0;
    }

    private static List<String> topK(List<String> ranked, int k) {
        if (k < 1) {
            throw new IllegalArgumentException("k must be >= 1");
        }
        return ranked.subList(0, Math.min(k, ranked.size()));
    }

    // ---------------------------------------------------------------- citations

    /** Share of distinct cited paths that are expected or acceptable; empty when nothing is cited. */
    public static OptionalDouble citationPrecision(Collection<String> citedPaths, Set<String> expectedOrAcceptable) {
        Set<String> cited = Set.copyOf(citedPaths);
        if (cited.isEmpty()) {
            return OptionalDouble.empty();
        }
        long ok = cited.stream().filter(expectedOrAcceptable::contains).count();
        return OptionalDouble.of((double) ok / cited.size());
    }

    /** Share of expected paths that were cited; empty when no path is expected. */
    public static OptionalDouble citationCoverage(Collection<String> citedPaths, Set<String> expected) {
        if (expected.isEmpty()) {
            return OptionalDouble.empty();
        }
        Set<String> cited = Set.copyOf(citedPaths);
        long covered = expected.stream().filter(cited::contains).count();
        return OptionalDouble.of((double) covered / expected.size());
    }

    /** Case-insensitive: every identifier occurs in the answer. Empty list passes. */
    public static boolean mentionsAll(String answer, List<String> identifiers) {
        if (identifiers.isEmpty()) {
            return true;
        }
        if (answer == null) {
            return false;
        }
        String a = answer.toLowerCase(Locale.ROOT);
        return identifiers.stream().allMatch(id -> a.contains(id.toLowerCase(Locale.ROOT)));
    }

    /**
     * Strict per-run correctness of an answerable question: found, at least one citation of an
     * expected or acceptable file, and every must-mention identifier present.
     */
    public static boolean strictCorrect(boolean found, Collection<String> citedPaths,
                                        Set<String> expectedOrAcceptable, boolean mentionsAll) {
        return found && citedPaths.stream().anyMatch(expectedOrAcceptable::contains) && mentionsAll;
    }

    // ---------------------------------------------------------------- per-question aggregation

    /** Number of passing runs (k of n). */
    public static int kOfN(List<Boolean> runs) {
        int k = 0;
        for (Boolean b : runs) {
            if (Boolean.TRUE.equals(b)) {
                k++;
            }
        }
        return k;
    }

    /** A question passes when a strict majority of its completed runs pass (2 of 3). */
    public static boolean questionPasses(List<Boolean> runs) {
        if (runs.isEmpty()) {
            throw new IllegalArgumentException("no completed runs");
        }
        return kOfN(runs) * 2 > runs.size();
    }

    /** True when every run gave the same verdict. */
    public static boolean consistent(List<Boolean> runs) {
        return runs.stream().distinct().count() <= 1;
    }

    // ---------------------------------------------------------------- statistics

    /** Wilson 95% score interval for k successes out of n; [NaN, NaN] when n == 0. */
    public static double[] wilson95(long k, long n) {
        if (k < 0 || n < 0 || k > n) {
            throw new IllegalArgumentException("need 0 <= k <= n");
        }
        if (n == 0) {
            return new double[]{Double.NaN, Double.NaN};
        }
        double z = 1.959963984540054;
        double p = (double) k / n;
        double z2 = z * z;
        double denom = 1 + z2 / n;
        double centre = (p + z2 / (2.0 * n)) / denom;
        double half = z * Math.sqrt(p * (1 - p) / n + z2 / (4.0 * n * n)) / denom;
        return new double[]{Math.max(0, centre - half), Math.min(1, centre + half)};
    }

    /** Nearest-rank percentile, p in (0, 100]. Null when there are no values. */
    public static Long percentile(List<Long> values, double p) {
        if (p <= 0 || p > 100) {
            throw new IllegalArgumentException("p must be in (0, 100]");
        }
        List<Long> sorted = new ArrayList<>();
        for (Long v : values) {
            if (v != null) {
                sorted.add(v);
            }
        }
        if (sorted.isEmpty()) {
            return null;
        }
        sorted.sort(null);
        int rank = (int) Math.ceil(p / 100.0 * sorted.size());
        return sorted.get(Math.max(rank, 1) - 1);
    }
}
