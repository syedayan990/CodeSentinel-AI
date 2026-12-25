package in.CodeSentinel.CodeSentinel_AI.eval.optimization;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OPT-IN Part 10 baseline-vs-optimized evaluation against a RUNNING application, through its public HTTP API.
 * Disabled unless {@code -Dcodesentinel.eval.live=true} AND {@code -Dcodesentinel.eval.optimization=true}. Against the
 * real OpenAI this makes PAID calls: run it only with explicit approval.
 *
 * <p>Run it twice on the same indexed repository: once with the app started with every Part 10 feature off (the
 * default; label {@code baseline}) and once with the features to evaluate switched on (label {@code after}), then
 * {@code compare}. Phases (workload {@code eval/answer/optimization-workload-v1.json}): COLD, REPEAT, PARAPHRASE,
 * SYMBOL and GUARD; see {@link OptimizationEvalMetrics} for the scoring. {@code compare} FAILS on any false cache hit,
 * a higher error rate or a correct-rate drop above {@link OptimizationEvalMetrics#MAX_CORRECT_RATE_DROP}.
 *
 * <pre>
 * $env:EVAL_JWT = "&lt;JWT&gt;"     # header only, never logged or written
 * .\mvnw.cmd -o test "-Dtest=OptimizationEvalIT#run" "-Dcodesentinel.eval.live=true" "-Dcodesentinel.eval.optimization=true" `
 *   "-Dsurefire.failIfNoSpecifiedTests=false" "-Deval.label=baseline" "-Deval.repoId=ID" "-Deval.baseUrl=http://localhost:8080"
 * .\mvnw.cmd -o test "-Dtest=OptimizationEvalIT#compare" ... "-Deval.baselineDir=DIR" "-Deval.afterDir=DIR"
 * </pre>
 * Optional: {@code -Deval.limit=N}, {@code -Deval.pricing=eval/pricing/openai-2026-12-26.json} (current
 * snapshot, also prices gpt-5.4-nano; {@code openai-2026-12-20.json} stays available for earlier baselines),
 * {@code -Deval.outDir}.
 * Output ({@code summary.json}, {@code requests.json}, {@code report.md}) holds ids, routes, models, token counts,
 * latencies and correctness flags only: no question or answer text.
 */
@EnabledIfSystemProperty(named = "codesentinel.eval.live", matches = "true")
@EnabledIfSystemProperty(named = "codesentinel.eval.optimization", matches = "true")
class OptimizationEvalIT {

    static final JsonMapper JSON = JsonMapper.builder().build();

    record Item(String phase, String id, String question, Boolean answerable, Set<String> files) {
    }

    @Test
    void run() throws Exception {
        String jwt = System.getenv("EVAL_JWT");
        assertTrue(jwt != null && !jwt.isBlank(), "set EVAL_JWT (sent as the Authorization header only)");
        String base = System.getProperty("eval.baseUrl", "http://localhost:8080");
        long repoId = Long.parseLong(System.getProperty("eval.repoId"));
        String label = System.getProperty("eval.label", "after");
        int limit = Integer.getInteger("eval.limit", Integer.MAX_VALUE);
        List<Item> items = workload(Path.of(System.getProperty("eval.workload",
                "eval/answer/optimization-workload-v1.json")), limit);
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        List<OptimizationEvalMetrics.Row> rows = new ArrayList<>();
        for (Item item : items) {
            rows.add(ask(http, base, jwt, repoId, item));
        }
        String pricingPath = System.getProperty("eval.pricing");
        JsonNode pricing = pricingPath == null ? null : JSON.readTree(Files.readString(Path.of(pricingPath)));
        Map<String, Object> summary = OptimizationEvalMetrics.summarize(label, rows, pricing);
        Path out = Path.of(System.getProperty("eval.outDir", Path.of(System.getProperty("java.io.tmpdir"),
                "codesentinel-eval", label + "-" + OffsetDateTime.now(ZoneOffset.UTC)
                        .format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + "-optimization").toString()));
        Files.createDirectories(out);
        Files.writeString(out.resolve("requests.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(rows));
        Files.writeString(out.resolve("summary.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(summary));
        Files.writeString(out.resolve("report.md"), report(summary), StandardCharsets.UTF_8);
        System.out.println("Optimization eval written to " + out);
    }

    @Test
    @SuppressWarnings("unchecked")
    void compare() throws Exception {
        Map<String, Object> before = JSON.readValue(Files.readString(Path.of(System.getProperty("eval.baselineDir"),
                "summary.json")), Map.class);
        Map<String, Object> after = JSON.readValue(Files.readString(Path.of(System.getProperty("eval.afterDir"),
                "summary.json")), Map.class);
        List<String> regressions = OptimizationEvalMetrics.regressions(before, after);
        System.out.println(regressions.isEmpty() ? "No quality regression." : "Regressions: " + regressions);
        assertTrue(regressions.isEmpty(), "quality regressions: " + regressions);
    }

    /** COLD + REPEAT (dataset), PARAPHRASE (scored as their reference), SYMBOL, GUARD (each after its primer). */
    static List<Item> workload(Path workloadFile, int limit) throws IOException {
        JsonNode w = JSON.readTree(Files.readString(workloadFile));
        JsonNode d = JSON.readTree(Files.readString(workloadFile.resolveSibling(
                Path.of(w.path("dataset").asString()).getFileName())));
        Map<String, JsonNode> byId = new LinkedHashMap<>();
        for (JsonNode q : d.path("questions")) {
            if (byId.size() < limit) {
                byId.put(q.path("id").asString(), q);
            }
        }
        List<Item> items = new ArrayList<>();
        for (String phase : List.of("COLD", "REPEAT")) {
            byId.values().forEach(q -> items.add(new Item(phase, q.path("id").asString(), q.path("question").asString(),
                    q.path("answerable").asBoolean(), files(q))));
        }
        for (JsonNode p : w.path("paraphrases")) {
            JsonNode ref = byId.get(p.path("of").asString());
            if (ref != null) {
                items.add(new Item("PARAPHRASE", p.path("id").asString() + "~" + ref.path("id").asString(),
                        p.path("question").asString(), ref.path("answerable").asBoolean(), files(ref)));
            }
        }
        for (JsonNode s : w.path("symbolQuestions")) {
            items.add(new Item("SYMBOL", s.path("id").asString(), s.path("question").asString(), true, files(s)));
        }
        Map<String, String> guardQuestions = new LinkedHashMap<>();
        w.path("guardPairs").forEach(g -> guardQuestions.put(g.path("id").asString(), g.path("question").asString()));
        for (JsonNode g : w.path("guardPairs")) {
            String after = g.path("after").asString();
            String primer = byId.containsKey(after) ? byId.get(after).path("question").asString()
                    : guardQuestions.get(after);
            if (primer == null) {
                continue;
            }
            items.add(new Item("GUARD", g.path("id").asString() + "-primer", primer, null, Set.of()));
            items.add(new Item("GUARD", g.path("id").asString(), g.path("question").asString(), null, Set.of()));
        }
        return items;
    }

    private static Set<String> files(JsonNode q) {
        Set<String> f = new HashSet<>();
        q.path("expectedFiles").forEach(n -> f.add(n.asString()));
        q.path("acceptableFiles").forEach(n -> f.add(n.asString()));
        return f;
    }

    static OptimizationEvalMetrics.Row ask(HttpClient http, String base, String jwt, long repoId, Item item)
            throws Exception {
        String body = JSON.writeValueAsString(Map.of("repoId", repoId, "question", item.question()));
        for (int attempt = 1; ; attempt++) {
            HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/api/chat")).timeout(Duration.ofSeconds(150))
                    .header("Authorization", "Bearer " + jwt).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
            long t0 = System.nanoTime();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            long clientMs = (System.nanoTime() - t0) / 1_000_000;
            if (res.statusCode() == 429 && attempt <= 5 && !res.body().contains("DAILY_TOKEN_BUDGET_EXCEEDED")) {
                long wait = res.headers().firstValue("Retry-After").map(Long::parseLong).orElse(10L);
                Thread.sleep(Math.min(70, wait) * 1000 + 500);          // chat rate limit; not counted as latency
                continue;
            }
            // the "-primer" GUARD rows only prime the cache: not scored, not false hits
            boolean primer = item.id().endsWith("-primer");
            String phase = primer ? "GUARD-PRIMER" : item.phase();
            if (res.statusCode() != 200) {
                return new OptimizationEvalMetrics.Row(phase, item.id(), res.statusCode(), null, false, null, 0, 0, 0,
                        clientMs, false, false, false, item.answerable());
            }
            JsonNode a = JSON.readTree(res.body());
            boolean cited = false;
            for (JsonNode c : a.path("citations")) {
                cited |= item.files().contains(c.path("filePath").asString());
            }
            JsonNode u = a.path("usage");
            return new OptimizationEvalMetrics.Row(phase, item.id(), 200, a.path("answeredBy").asString(null),
                    a.path("llmCalled").asBoolean(), a.path("model").asString(null), u.path("promptTokens").asLong(0),
                    u.path("completionTokens").asLong(0), a.path("latencyMs").asLong(), clientMs,
                    a.path("found").asBoolean(), a.path("grounded").asBoolean(), cited, item.answerable());
        }
    }

    @SuppressWarnings("unchecked")
    static String report(Map<String, Object> summary) {
        StringBuilder sb = new StringBuilder("# CodeSentinel Part 10 eval: ").append(summary.get("label")).append("\n\n");
        sb.append("| Phase | Requests | Errors | LLM calls | answeredBy | Tokens in/out | Est. USD | p50 ms | p95 ms | Correct | False hits |\n");
        sb.append("|---|---|---|---|---|---|---|---|---|---|---|\n");
        Map<String, Object> phases = new LinkedHashMap<>((Map<String, Object>) summary.get("phases"));
        phases.put("TOTAL", summary.get("total"));
        phases.forEach((name, v) -> {
            Map<String, Object> m = (Map<String, Object>) v;
            sb.append("| ").append(name).append(" | ").append(m.get("requests")).append(" | ").append(m.get("errors"))
                    .append(" | ").append(m.get("llmCalls")).append(" | ").append(m.get("answeredBy")).append(" | ")
                    .append(m.get("promptTokens")).append('/').append(m.get("completionTokens")).append(" | ")
                    .append(m.get("estimatedUsd")).append(" | ").append(m.get("p50Ms")).append(" | ")
                    .append(m.get("p95Ms")).append(" | ").append(m.get("correctRate")).append(" | ")
                    .append(m.get("falseHits")).append(" |\n");
        });
        return sb.toString();
    }
}
