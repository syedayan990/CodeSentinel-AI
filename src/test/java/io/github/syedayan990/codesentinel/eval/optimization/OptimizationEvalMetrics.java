package io.github.syedayan990.codesentinel.eval.optimization;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Optimization evaluation metrics (pure; unit-tested offline). One {@link Row} per measured request; nothing about the
 * question or answer text is kept, only ids, routes, models, counts and latencies.
 *
 * <p>Correctness is stricter than "found and cited something":
 * <ul>
 *   <li>answerable: HTTP 200 AND found AND grounded AND at least one citation of an expected / acceptable file;</li>
 *   <li>unanswerable: HTTP 200 AND not found;</li>
 *   <li>any non-200 response is a FAILURE (counted in the error rate and as incorrect, never dropped);</li>
 *   <li>GUARD questions (asked after a primer they differ from only in a number, min/max, negation, polarity, role
 *       or call direction) are not scored for correctness: any answer from {@code cache} or {@code semantic_cache} is
 *       a FALSE HIT, and the run must have none.</li>
 * </ul>
 */
public final class OptimizationEvalMetrics {

    public static final List<String> PHASES = List.of("COLD", "REPEAT", "PARAPHRASE", "SYMBOL", "GUARD");
    static final Set<String> CACHE_ROUTES = Set.of("cache", "semantic_cache");

    /** Max allowed drop of the correct rate (after vs baseline) per phase before it counts as a regression. */
    public static final double MAX_CORRECT_RATE_DROP = 0.02;

    private OptimizationEvalMetrics() {
    }

    /** One measured request. {@code answerable} null = not scored (GUARD). */
    public record Row(String phase, String id, int http, String answeredBy, boolean llmCalled, String model,
                      long promptTokens, long completionTokens, long serverMs, long clientMs, boolean found,
                      boolean grounded, boolean citedExpected, Boolean answerable) {

        /** Null for unscored rows. */
        public Boolean correct() {
            if (answerable == null) {
                return null;
            }
            if (http != 200) {
                return false;
            }
            return answerable ? found && grounded && citedExpected : !found;
        }

        public boolean falseHit() {
            return "GUARD".equals(phase) && http == 200 && CACHE_ROUTES.contains(answeredBy);
        }
    }

    /** Per-phase and total summary; {@code pricing} may be null (cost then null). */
    public static Map<String, Object> summarize(String label, List<Row> rows, JsonNode pricing) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("label", label);
        Map<String, Object> phases = new LinkedHashMap<>();
        for (String phase : PHASES) {
            List<Row> p = rows.stream().filter(r -> r.phase().equals(phase)).toList();
            if (!p.isEmpty()) {
                phases.put(phase, phase(p, pricing));
            }
        }
        out.put("phases", phases);
        out.put("total", phase(rows, pricing));
        return out;
    }

    static Map<String, Object> phase(List<Row> rows, JsonNode pricing) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("requests", rows.size());
        m.put("errors", rows.stream().filter(r -> r.http() != 200).count());
        m.put("errorRate", rate(rows.stream().filter(r -> r.http() != 200).count(), rows.size()));
        m.put("llmCalls", rows.stream().filter(Row::llmCalled).count());
        Map<String, Long> routes = new LinkedHashMap<>();
        rows.forEach(r -> routes.merge(r.answeredBy() == null ? "error" : r.answeredBy(), 1L, Long::sum));
        m.put("answeredBy", routes);
        Map<String, Long> models = new LinkedHashMap<>();
        rows.stream().filter(Row::llmCalled).forEach(r -> models.merge(r.model() == null ? "?" : r.model(), 1L, Long::sum));
        m.put("models", models);
        m.put("promptTokens", rows.stream().mapToLong(Row::promptTokens).sum());
        m.put("completionTokens", rows.stream().mapToLong(Row::completionTokens).sum());
        m.put("estimatedUsd", cost(rows, pricing));
        List<Long> latencies = rows.stream().filter(r -> r.http() == 200).map(Row::serverMs).sorted().toList();
        m.put("p50Ms", percentile(latencies, 50));
        m.put("p95Ms", percentile(latencies, 95));
        List<Row> scored = rows.stream().filter(r -> r.correct() != null).toList();
        m.put("scored", scored.size());
        m.put("correctRate", scored.isEmpty() ? null : rate(scored.stream().filter(Row::correct).count(), scored.size()));
        m.put("falseHits", rows.stream().filter(Row::falseHit).count());
        return m;
    }

    /** USD per the pricing snapshot ({@code models.<name>.inputPerMillion / outputPerMillion}); null if any is unpriced. */
    static Double cost(List<Row> rows, JsonNode pricing) {
        if (pricing == null) {
            return null;
        }
        double usd = 0;
        for (Row r : rows) {
            if (!r.llmCalled() && r.promptTokens() == 0 && r.completionTokens() == 0) {
                continue;
            }
            JsonNode price = price(pricing, r.model());
            if (price == null) {
                return null;                     // never guess a price
            }
            usd += r.promptTokens() / 1e6 * price.path("inputPerMillion").asDouble()
                    + r.completionTokens() / 1e6 * price.path("outputPerMillion").asDouble();
        }
        return Math.round(usd * 1e6) / 1e6;
    }

    private static JsonNode price(JsonNode pricing, String model) {
        if (model == null) {
            return null;
        }
        JsonNode models = pricing.path("models");
        if (models.has(model)) {
            return models.get(model);
        }
        JsonNode alias = pricing.path("aliases").get(model);
        return alias != null && models.has(alias.asString()) ? models.get(alias.asString()) : null;
    }

    static Long percentile(List<Long> sorted, int p) {
        if (sorted.isEmpty()) {
            return null;
        }
        int idx = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, idx)));
    }

    private static double rate(long part, long whole) {
        return whole == 0 ? 0 : Math.round(1000.0 * part / whole) / 1000.0;
    }

    /**
     * Quality regressions of {@code after} against {@code baseline} (summaries from {@link #summarize}): any false hit,
     * a higher error rate, or a correct-rate drop above {@link #MAX_CORRECT_RATE_DROP} in a phase scored in both.
     */
    @SuppressWarnings("unchecked")
    public static List<String> regressions(Map<String, Object> baseline, Map<String, Object> after) {
        List<String> out = new ArrayList<>();
        Map<String, Object> bp = (Map<String, Object>) baseline.get("phases");
        Map<String, Object> ap = (Map<String, Object>) after.get("phases");
        for (String phase : PHASES) {
            Map<String, Object> a = (Map<String, Object>) ap.get(phase);
            if (a == null) {
                continue;
            }
            if (((Number) a.get("falseHits")).longValue() > 0) {
                out.add(phase + ": " + a.get("falseHits") + " false cache hit(s)");
            }
            Map<String, Object> b = (Map<String, Object>) bp.get(phase);
            if (b == null) {
                continue;
            }
            if (((Number) a.get("errorRate")).doubleValue() > ((Number) b.get("errorRate")).doubleValue()) {
                out.add(phase + ": error rate " + b.get("errorRate") + " -> " + a.get("errorRate"));
            }
            Object bc = b.get("correctRate");
            Object ac = a.get("correctRate");
            if (bc != null && ac != null
                    && ((Number) bc).doubleValue() - ((Number) ac).doubleValue() > MAX_CORRECT_RATE_DROP) {
                out.add(phase + ": correct rate " + bc + " -> " + ac);
            }
        }
        return out;
    }
}
