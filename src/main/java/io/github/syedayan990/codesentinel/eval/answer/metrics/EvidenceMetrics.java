package io.github.syedayan990.codesentinel.eval.answer.metrics;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;

/**
 * Line-range metrics for the RAG quality dataset ({@code eval/quality/rag-quality-v2.json}), next to the file-level
 * {@link AnswerMetrics}. Pure functions, no I/O.
 *
 * <p><b>Retrieval</b> is scored separately from <b>answers</b>. A retrieved or cited span counts for an evidence span
 * when it is in the same file and the line ranges overlap.
 *
 * <p>Answer quality comes from {@link HumanGrade}s: a person (not a model) decides which claims are correct and
 * supported and which expected facts are present. Answer length is not an input anywhere, so a longer answer cannot
 * score better by being longer; extra unsupported claims only raise the unsupported-claim rate.
 */
public final class EvidenceMetrics {

    private EvidenceMetrics() {
    }

    /** A file path and an inclusive 1-based line range. */
    public record Span(String path, int startLine, int endLine) {
        public Span {
            Objects.requireNonNull(path, "path");
            if (startLine < 1 || endLine < startLine) {
                throw new IllegalArgumentException("invalid line range " + startLine + "-" + endLine);
            }
        }

        public boolean overlaps(Span o) {
            return o != null && path.equals(o.path) && startLine <= o.endLine && o.startLine <= endLine;
        }
    }

    // ------------------------------------------------------------------ retrieval

    /** True when any of the first k ranked spans overlaps any required span. */
    public static boolean hitAtK(List<Span> ranked, Collection<Span> required, int k) {
        for (Span s : top(ranked, k)) {
            if (anyOverlap(s, required)) {
                return true;
            }
        }
        return false;
    }

    /** Fraction of required spans overlapped by at least one of the first k ranked spans; empty without required spans. */
    public static OptionalDouble recallAtK(List<Span> ranked, Collection<Span> required, int k) {
        if (required == null || required.isEmpty()) {
            return OptionalDouble.empty();
        }
        List<Span> topK = top(ranked, k);
        long covered = required.stream().filter(r -> anyOverlap(r, topK)).count();
        return OptionalDouble.of((double) covered / required.size());
    }

    /** 1 / rank of the first ranked span that overlaps a required span; 0 when none does. */
    public static double reciprocalRank(List<Span> ranked, Collection<Span> required) {
        for (int i = 0; i < ranked.size(); i++) {
            if (anyOverlap(ranked.get(i), required)) {
                return 1.0 / (i + 1);
            }
        }
        return 0.0;
    }

    /** Correct NOT_FOUND decision: unanswerable questions must be refused, answerable ones must not be. */
    public static boolean correctNotFound(boolean answerable, boolean systemSaidNotFound) {
        return answerable != systemSaidNotFound;
    }

    /**
     * Per-channel contribution before fusion. For each channel (e.g. VECTOR, KEYWORD, IDENTIFIER): the fraction of
     * required spans it retrieved at all, and how many required spans ONLY that channel retrieved.
     */
    public static Map<String, ChannelContribution> channelContribution(Map<String, List<Span>> channels,
                                                                       Collection<Span> required) {
        Map<String, ChannelContribution> out = new LinkedHashMap<>();
        if (required == null || required.isEmpty()) {
            return out;
        }
        for (Map.Entry<String, List<Span>> ch : channels.entrySet()) {
            int found = 0;
            int only = 0;
            for (Span r : required) {
                if (!anyOverlap(r, ch.getValue())) {
                    continue;
                }
                found++;
                boolean elsewhere = channels.entrySet().stream()
                        .anyMatch(other -> !other.getKey().equals(ch.getKey()) && anyOverlap(r, other.getValue()));
                if (!elsewhere) {
                    only++;
                }
            }
            out.put(ch.getKey(), new ChannelContribution((double) found / required.size(), only));
        }
        return out;
    }

    public record ChannelContribution(double requiredRecall, int requiredOnlyThisChannel) {
    }

    /**
     * Concentration of a final top-K list: spans overlapping an earlier span of the same file (duplicates), distinct
     * files, and the largest share of the list held by one file (1.0 = every slot is the same file).
     */
    public static Concentration concentration(List<Span> topK) {
        if (topK == null || topK.isEmpty()) {
            return new Concentration(0, 0, 0.0);
        }
        int duplicates = 0;
        Map<String, Integer> perFile = new HashMap<>();
        List<Span> seen = new ArrayList<>();
        for (Span s : topK) {
            if (anyOverlap(s, seen)) {
                duplicates++;
            }
            seen.add(s);
            perFile.merge(s.path(), 1, Integer::sum);
        }
        int max = perFile.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        return new Concentration(duplicates, perFile.size(), (double) max / topK.size());
    }

    public record Concentration(int duplicates, int distinctFiles, double maxFileShare) {
    }

    // ------------------------------------------------------------------ answers

    /** Fraction of cited spans that overlap required or acceptable evidence; empty when nothing was cited. */
    public static OptionalDouble citationPrecision(List<Span> cited, Collection<Span> required, Collection<Span> acceptable) {
        if (cited == null || cited.isEmpty()) {
            return OptionalDouble.empty();
        }
        List<Span> allowed = new ArrayList<>(required == null ? List.of() : required);
        if (acceptable != null) {
            allowed.addAll(acceptable);
        }
        long ok = cited.stream().filter(c -> anyOverlap(c, allowed)).count();
        return OptionalDouble.of((double) ok / cited.size());
    }

    /** Fraction of required spans overlapped by at least one cited span; empty without required spans. */
    public static OptionalDouble citationCoverage(List<Span> cited, Collection<Span> required) {
        if (required == null || required.isEmpty()) {
            return OptionalDouble.empty();
        }
        List<Span> c = cited == null ? List.of() : cited;
        long covered = required.stream().filter(r -> anyOverlap(r, c)).count();
        return OptionalDouble.of((double) covered / required.size());
    }

    /**
     * One person's grade of one answer against the dataset's expected facts and the pinned source.
     *
     * @param claimsTotal       factual claims the answer makes
     * @param claimsIncorrect   claims the pinned source contradicts
     * @param claimsUnsupported claims the cited evidence does not support (includes incorrect ones that are uncited)
     * @param factsExpected     expected facts listed in the dataset (0 for unanswerable questions)
     * @param factsPresent      expected facts the answer states correctly
     */
    public record HumanGrade(boolean answerable, boolean saidNotFound, int claimsTotal, int claimsIncorrect,
                             int claimsUnsupported, int factsExpected, int factsPresent) {
        public HumanGrade {
            if (claimsTotal < 0 || claimsIncorrect < 0 || claimsUnsupported < 0 || factsExpected < 0 || factsPresent < 0
                    || claimsIncorrect > claimsTotal || claimsUnsupported > claimsTotal || factsPresent > factsExpected) {
                throw new IllegalArgumentException("inconsistent grade");
            }
        }
    }

    /** Means over graded answers; each value is empty when no answer qualifies for it. */
    public record AnswerSummary(OptionalDouble factualCorrectness, OptionalDouble completeness,
                                OptionalDouble unsupportedClaimRate, OptionalDouble correctNotFoundAnswerRate, int graded) {
    }

    public static AnswerSummary summarize(List<HumanGrade> grades) {
        List<Double> correctness = new ArrayList<>();
        List<Double> completeness = new ArrayList<>();
        List<Double> unsupported = new ArrayList<>();
        List<Double> notFound = new ArrayList<>();
        for (HumanGrade g : grades) {
            notFound.add(correctNotFound(g.answerable(), g.saidNotFound()) ? 1.0 : 0.0);
            if (g.claimsTotal() > 0) {
                correctness.add((double) (g.claimsTotal() - g.claimsIncorrect()) / g.claimsTotal());
                unsupported.add((double) g.claimsUnsupported() / g.claimsTotal());
            }
            if (g.answerable() && g.factsExpected() > 0) {
                completeness.add((double) g.factsPresent() / g.factsExpected());
            }
        }
        return new AnswerSummary(mean(correctness), mean(completeness), mean(unsupported), mean(notFound), grades.size());
    }

    // ------------------------------------------------------------------ helpers

    private static List<Span> top(List<Span> ranked, int k) {
        if (ranked == null || k <= 0) {
            return List.of();
        }
        return ranked.subList(0, Math.min(k, ranked.size()));
    }

    private static boolean anyOverlap(Span s, Collection<Span> others) {
        if (others == null) {
            return false;
        }
        for (Span o : others) {
            if (s.overlaps(o)) {
                return true;
            }
        }
        return false;
    }

    private static OptionalDouble mean(List<Double> values) {
        return values.isEmpty() ? OptionalDouble.empty()
                : OptionalDouble.of(values.stream().mapToDouble(Double::doubleValue).average().orElse(0));
    }
}
