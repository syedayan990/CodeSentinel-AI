package io.github.syedayan990.codesentinel.eval.answer.report;

import io.github.syedayan990.codesentinel.eval.answer.checkpoint.CheckpointStore.EventType;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.EvalKey;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.ResumePlanner;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.RunManifest;
import io.github.syedayan990.codesentinel.eval.answer.dataset.AnswerDataset;
import io.github.syedayan990.codesentinel.eval.answer.dataset.AnswerDataset.Question;
import io.github.syedayan990.codesentinel.eval.answer.json.MiniJson;
import io.github.syedayan990.codesentinel.eval.answer.metrics.AnswerMetrics;
import io.github.syedayan990.codesentinel.eval.answer.pricing.CostCalculator;
import io.github.syedayan990.codesentinel.eval.answer.pricing.CostCalculator.CostResult;
import io.github.syedayan990.codesentinel.eval.answer.pricing.CostCalculator.CostSummary;
import io.github.syedayan990.codesentinel.eval.answer.pricing.PricingSnapshot;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.CallKind;
import io.github.syedayan990.codesentinel.rag.trace.UsageRecord;
import io.github.syedayan990.codesentinel.rag.trace.UsageStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Builds the JSON summary and Markdown report of one run (one mode) from its checkpoint
 * history only. Inputs carry no answer, prompt or excerpt text and no database ids, so the
 * report cannot contain them.
 *
 * <p>Coverage is explicit: dataset size, planned, completed, failed, interrupted attempts
 * (the complete history, including attempts whose unit later succeeded), exhausted,
 * pending-retry and unattempted units. Question-level statistics (a question passes on a
 * strict majority of its runs; Wilson intervals over questions) are kept separate from
 * run-level statistics (each repetition counted separately, never treated as independent
 * questions).
 *
 * <p>Answer "correctness" here is a deterministic lexical PROXY, labelled as such everywhere.
 */
public final class ReportBuilder {

    public static final int K = 6;

    public static final String PROXY_NOTE = "PROXY metric: strictProxy = found + at least one expected/acceptable "
            + "file cited + every must-mention identifier present (case-insensitive lexical check). "
            + "It does not prove semantic correctness; judge that manually against expectedFacts.";

    public record Report(Map<String, Object> json, String markdown) {
    }

    private ReportBuilder() {
    }

    public static Report build(RunManifest manifest, AnswerDataset dataset, PricingSnapshot pricing,
                               List<Map<String, Object>> events, Map<String, Object> budget,
                               Map<String, Object> environment) {
        if (!manifest.datasetSha256().equals(dataset.sha256())) {
            throw new IllegalArgumentException("Dataset does not match the run manifest");
        }
        if (!manifest.pricingSha256().equals(pricing.contentSha256())
                || !manifest.pricingSnapshotId().equals(pricing.snapshotId())) {
            throw new IllegalArgumentException("Pricing snapshot does not match the run manifest");
        }
        Map<String, Question> byId = new HashMap<>();
        for (Question q : dataset.questions()) {
            byId.put(q.id(), q);
        }
        for (String id : manifest.plannedQuestionIds()) {
            if (!byId.containsKey(id)) {
                throw new IllegalArgumentException("Planned question " + id + " is not in the dataset");
            }
        }

        ResumePlanner.Plan plan = ResumePlanner.plan(events, manifest);
        List<RunResult> results = new ArrayList<>();
        Map<EvalKey.Unit, RunResult> byUnit = new LinkedHashMap<>();
        Set<EvalKey.Unit> attempted = new HashSet<>();
        for (Map<String, Object> e : events) {
            EventType type = EventType.valueOf((String) e.get("type"));
            if (type.runLevel()) {
                continue;
            }
            EvalKey key = EvalKey.fromEvent(e);
            attempted.add(key.unit());
            if (type == EventType.COMPLETED || type == EventType.FAILED) {
                Map<String, Object> raw = MiniJson.obj(e, "result");
                if (raw == null) {
                    throw new IllegalArgumentException(type + " without result for " + key);
                }
                RunResult r = RunResult.fromMap(raw);
                if (!r.questionId().equals(key.questionId()) || r.repetition() != key.repetition()
                        || !r.mode().equals(key.mode()) || r.attempt() != key.attempt()) {
                    throw new IllegalArgumentException("Result does not match its event key " + key);
                }
                if ((type == EventType.COMPLETED) != r.evaluated()) {
                    throw new IllegalArgumentException("Event type " + type + " disagrees with outcome " + r.outcome());
                }
                results.add(r);
                if (byUnit.put(key.unit(), r) != null) {
                    throw new IllegalArgumentException("Two results for unit " + key.unit());
                }
            }
        }
        List<EvalKey> interrupted = new ArrayList<>(plan.interruptedHistory());
        interrupted.addAll(plan.markInterrupted());   // still dangling (process died; not yet marked)

        Map<String, Object> json = new LinkedHashMap<>();
        json.put("label", manifest.dirtyWorkingTree() ? "EXPLORATORY" : "BASELINE_CANDIDATE");
        json.put("metricsLabel", "PROXY (deterministic lexical checks; not semantic correctness)");
        json.put("manifest", manifest.toMap());
        Map<String, Object> pricingInfo = new LinkedHashMap<>();
        pricingInfo.put("snapshotId", pricing.snapshotId());
        pricingInfo.put("contentSha256", pricing.contentSha256());
        pricingInfo.put("effectiveDate", pricing.effectiveDate());
        pricingInfo.put("retrievedDate", pricing.retrievedDate());
        pricingInfo.put("tier", pricing.tier());
        pricingInfo.put("sourceUrls", pricing.sourceUrls());
        json.put("pricing", pricingInfo);
        json.put("environment", environment == null ? Map.of() : new TreeMap<>(environment));

        // ---------------------------------------------------------------- coverage
        List<EvalKey.Unit> planned = manifest.plannedUnits();
        Set<EvalKey.Unit> exhaustedSet = new HashSet<>(plan.exhausted());
        int completedUnits = 0, failedUnits = 0, unattemptedUnits = 0, pendingRetryUnits = 0;
        for (EvalKey.Unit u : planned) {
            RunResult r = byUnit.get(u);
            if (r != null) {
                if (r.evaluated()) completedUnits++;
                else failedUnits++;
            } else if (!exhaustedSet.contains(u)) {
                if (attempted.contains(u)) pendingRetryUnits++;
                else unattemptedUnits++;
            }
        }
        Map<String, Object> coverage = new LinkedHashMap<>();
        coverage.put("datasetQuestions", dataset.questions().size());
        coverage.put("plannedQuestions", manifest.plannedQuestionIds().size());
        coverage.put("repetitions", manifest.repetitions());
        coverage.put("plannedUnits", planned.size());
        coverage.put("completedUnits", completedUnits);
        coverage.put("failedUnits", failedUnits);
        coverage.put("interruptedAttempts", interrupted.size());
        coverage.put("exhaustedUnits", plan.exhausted().size());
        coverage.put("pendingRetryUnits", pendingRetryUnits);
        coverage.put("unattemptedUnits", unattemptedUnits);
        int fullyEvaluatedQ = 0, partlyQ = 0, notEvaluatedQ = 0;
        for (String id : manifest.plannedQuestionIds()) {
            int n = 0;
            for (int rep = 1; rep <= manifest.repetitions(); rep++) {
                RunResult r = byUnit.get(new EvalKey.Unit(id, rep, manifest.mode()));
                if (r != null && r.evaluated()) n++;
            }
            if (n == manifest.repetitions()) fullyEvaluatedQ++;
            else if (n > 0) partlyQ++;
            else notEvaluatedQ++;
        }
        coverage.put("questionsFullyEvaluated", fullyEvaluatedQ);
        coverage.put("questionsPartlyEvaluated", partlyQ);
        coverage.put("questionsNotEvaluated", notEvaluatedQ);
        json.put("coverage", coverage);

        // ---------------------------------------------------------------- question-level
        int ansEval = 0, ansEvalPass = 0, ansPlanned = 0, ansPlannedPass = 0;
        int unEval = 0, unEvalFalseFound = 0, unPlanned = 0, unPlannedCorrect = 0;
        int consistentQ = 0, consistencyQ = 0, holdEval = 0, holdEvalPass = 0;
        Map<String, int[]> cat = new TreeMap<>();
        for (String id : manifest.plannedQuestionIds()) {
            Question q = byId.get(id);
            List<Boolean> evaluatedVerdicts = new ArrayList<>();
            List<Boolean> plannedVerdicts = new ArrayList<>();
            for (int rep = 1; rep <= manifest.repetitions(); rep++) {
                RunResult r = byUnit.get(new EvalKey.Unit(id, rep, manifest.mode()));
                boolean ok = r != null && r.evaluated() && verdict(q, r);
                plannedVerdicts.add(ok);
                if (r != null && r.evaluated()) evaluatedVerdicts.add(ok);
            }
            boolean plannedPass = AnswerMetrics.questionPasses(plannedVerdicts);
            int[] c = cat.computeIfAbsent(q.category().name(), k -> new int[2]);
            c[0]++;
            if (plannedPass) c[1]++;
            if (q.answerable()) {
                ansPlanned++;
                if (plannedPass) ansPlannedPass++;
            } else {
                unPlanned++;
                if (plannedPass) unPlannedCorrect++;
            }
            if (evaluatedVerdicts.isEmpty()) {
                continue;
            }
            boolean evalPass = AnswerMetrics.questionPasses(evaluatedVerdicts);
            if (q.answerable()) {
                ansEval++;
                if (evalPass) ansEvalPass++;
                if (q.split() == AnswerDataset.Split.HOLDOUT) {
                    holdEval++;
                    if (evalPass) holdEvalPass++;
                }
            } else {
                unEval++;
                if (!evalPass) unEvalFalseFound++;
            }
            if (evaluatedVerdicts.size() == manifest.repetitions() && manifest.repetitions() > 1) {
                consistencyQ++;
                if (AnswerMetrics.consistent(evaluatedVerdicts)) consistentQ++;
            }
        }
        Map<String, Object> ql = new LinkedHashMap<>();
        ql.put("note", PROXY_NOTE + " Question-level: a question passes when a strict majority of its runs pass; "
                + "intervals are Wilson 95% over questions.");
        ql.put("strictProxyEvaluatedQuestions", rate(ansEvalPass, ansEval));
        ql.put("strictProxyPlannedQuestionsConservative", rate(ansPlannedPass, ansPlanned));
        ql.put("falseFoundEvaluatedQuestions", rate(unEvalFalseFound, unEval));
        ql.put("correctNotFoundPlannedQuestionsConservative", rate(unPlannedCorrect, unPlanned));
        ql.put("holdoutStrictProxyEvaluatedQuestions", rate(holdEvalPass, holdEval));
        ql.put("consistentAcrossRepetitions", rate(consistentQ, consistencyQ));
        Map<String, Object> byCat = new TreeMap<>();
        cat.forEach((k, v) -> byCat.put(k, Map.of("plannedQuestions", v[0], "passingConservative", v[1])));
        ql.put("byCategoryConservative", byCat);
        json.put("questionLevel", ql);

        // ---------------------------------------------------------------- run-level
        List<RunResult> done = byUnit.values().stream().filter(RunResult::evaluated).toList();
        int ansRuns = 0, strictRuns = 0, falseNotFoundRuns = 0, unRuns = 0, falseFoundRuns = 0;
        int foundRuns = 0, groundedRuns = 0, llmCalledRuns = 0;
        List<Double> hit = new ArrayList<>(), recall = new ArrayList<>(), sentRecall = new ArrayList<>(),
                rr = new ArrayList<>(), precision = new ArrayList<>(), coverageList = new ArrayList<>();
        for (RunResult r : done) {
            Question q = byId.get(r.questionId());
            boolean found = Boolean.TRUE.equals(r.found());
            if (Boolean.TRUE.equals(r.llmCalled())) llmCalledRuns++;
            if (q.answerable()) {
                ansRuns++;
                if (verdict(q, r)) strictRuns++;
                if (!found) falseNotFoundRuns++;
                Set<String> expected = Set.copyOf(q.expectedFiles());
                hit.add(AnswerMetrics.hitAtK(r.rankedPaths(), expected, K));
                AnswerMetrics.recallAtK(r.rankedPaths(), expected, K).ifPresent(recall::add);
                if (!r.sentPaths().isEmpty()) {
                    AnswerMetrics.recallAtK(r.sentPaths(), expected, r.sentPaths().size()).ifPresent(sentRecall::add);
                }
                rr.add(AnswerMetrics.reciprocalRank(r.rankedPaths(), expected));
                AnswerMetrics.citationPrecision(r.citedPaths(), q.expectedOrAcceptable()).ifPresent(precision::add);
                AnswerMetrics.citationCoverage(r.citedPaths(), expected).ifPresent(coverageList::add);
                if (found) {
                    foundRuns++;
                    if (Boolean.TRUE.equals(r.grounded())) groundedRuns++;
                }
            } else {
                unRuns++;
                if (found) falseFoundRuns++;
            }
        }
        Map<String, Object> rl = new LinkedHashMap<>();
        rl.put("note", "Run-level rates count each repetition separately; repetitions are NOT independent "
                + "questions, so these are not used for intervals. " + PROXY_NOTE);
        rl.put("evaluatedRuns", done.size());
        rl.put("strictProxyRuns", rate(strictRuns, ansRuns));
        rl.put("falseNotFoundRuns", rate(falseNotFoundRuns, ansRuns));
        rl.put("falseFoundRuns", rate(falseFoundRuns, unRuns));
        rl.put("groundedWhenFoundRuns", rate(groundedRuns, foundRuns));
        rl.put("llmCalledRuns", rate(llmCalledRuns, done.size()));
        json.put("runLevel", rl);

        Map<String, Object> retrieval = new LinkedHashMap<>();
        retrieval.put("note", "Run-level, over evaluated runs of answerable questions; expected files only. "
                + "ranked = fused retrieval candidates; sent = excerpts actually included in the prompt.");
        retrieval.put("k", K);
        retrieval.put("hitAtK", mean(hit));
        retrieval.put("recallAtK", mean(recall));
        retrieval.put("recallOfSentExcerpts", mean(sentRecall));
        retrieval.put("mrr", mean(rr));
        retrieval.put("citationPrecision", mean(precision));
        retrieval.put("citationCoverage", mean(coverageList));
        json.put("retrieval", retrieval);

        // ---------------------------------------------------------------- latency
        Map<String, Object> latency = new LinkedHashMap<>();
        latency.put("totalMs", p50p95(done.stream().map(RunResult::totalMs).toList()));
        Map<String, Object> stages = new TreeMap<>();
        for (String stage : done.stream().flatMap(r -> r.stageMs().keySet().stream()).collect(Collectors.toSet())) {
            stages.put(stage, p50p95(done.stream().map(r -> r.stageMs().get(stage)).toList()));
        }
        latency.put("stagesMs", stages);
        if ("STREAM".equals(manifest.mode())) {
            latency.put("providerFirstChunkMs", p50p95(done.stream().map(RunResult::providerFirstChunkMs).toList()));
            latency.put("providerFirstTextMs", p50p95(done.stream().map(RunResult::providerFirstTextMs).toList()));
            latency.put("sinkFirstTokenMs", p50p95(done.stream().map(RunResult::sinkFirstTokenMs).toList()));
            latency.put("streamDoneMs", p50p95(done.stream().map(RunResult::streamDoneMs).toList()));
            latency.put("note", "TTFT marks are measured from trace creation (before permission/embedding). "
                    + "sinkFirstToken is in-process delivery to the eval sink, not browser or network receipt.");
        }
        json.put("latency", latency);

        // ---------------------------------------------------------------- usage and cost (all results)
        CostCalculator costs = new CostCalculator(pricing);
        List<CostResult> perResult = new ArrayList<>();
        Map<String, Integer> chatStatus = new TreeMap<>(), embStatus = new TreeMap<>();
        Map<String, Integer> chatModels = new TreeMap<>(), embModels = new TreeMap<>();
        long input = 0, output = 0, cached = 0, reasoning = 0, embIn = 0;
        int chatCalls = 0, embCalls = 0, attempts = 0, attemptsUnknown = 0, anomalies = 0;
        for (RunResult r : results) {
            chatCalls += r.chatLogicalCalls();
            embCalls += r.embeddingLogicalCalls();
            anomalies += r.accountingAnomalies();
            for (Integer a : new Integer[]{r.chatLogicalCalls() > 0 ? r.chatHttpAttempts() : Integer.valueOf(0),
                    r.embeddingLogicalCalls() > 0 ? r.embeddingHttpAttempts() : Integer.valueOf(0)}) {
                if (a == null) attemptsUnknown++;
                else attempts += a;
            }
            UsageRecord cu = r.chatUsage() == null ? UsageRecord.missing() : r.chatUsage();
            UsageRecord eu = r.embeddingUsage() == null ? UsageRecord.missing() : r.embeddingUsage();
            chatStatus.merge(cu.status().name(), 1, Integer::sum);
            embStatus.merge(eu.status().name(), 1, Integer::sum);
            if (r.responseModel() != null) chatModels.merge(r.responseModel(), 1, Integer::sum);
            if (r.embeddingModel() != null) embModels.merge(r.embeddingModel(), 1, Integer::sum);
            if (cu.status() == UsageStatus.REPORTED) {
                input += cu.inputTokens();
                output += cu.outputTokens();
                if (cu.cachedInputTokens() != null) cached += cu.cachedInputTokens();
                if (cu.reasoningTokens() != null) reasoning += cu.reasoningTokens();
            }
            if (eu.status() == UsageStatus.REPORTED) embIn += eu.inputTokens();
            CostResult c1 = costs.cost(CallKind.CHAT, r.responseModel(), cu);
            CostResult c2 = costs.cost(CallKind.EMBEDDING, r.embeddingModel(), eu);
            perResult.add(c1.known() && c2.known()
                    ? new CostResult(c1.usd().add(c2.usd()), null, null)
                    : new CostResult(null, c1.known() ? "EMBEDDING_" + c2.unknownReason() : "CHAT_" + c1.unknownReason(), null));
        }
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("chatLogicalCalls", chatCalls);
        usage.put("embeddingLogicalCalls", embCalls);
        usage.put("httpAttemptsKnownSum", attempts);
        usage.put("callsWithUnknownHttpAttempts", attemptsUnknown);
        usage.put("interruptedAttemptsUsage", "UNKNOWN (" + interrupted.size() + " attempts)");
        usage.put("chatUsageStatus", chatStatus);
        usage.put("embeddingUsageStatus", embStatus);
        usage.put("chatResponseModels", chatModels);
        usage.put("embeddingResponseModels", embModels);
        usage.put("reportedChatInputTokens", input);
        usage.put("reportedChatOutputTokens", output);
        usage.put("reportedCachedInputTokens", cached);
        usage.put("reportedReasoningTokens", reasoning);
        usage.put("reportedEmbeddingInputTokens", embIn);
        usage.put("accountingAnomalies", anomalies);
        usage.put("note", "Token sums cover REPORTED usage only; see status counts. Provider retries are HTTP "
                + "attempts, not logical calls; failed attempts' tokens are never reported by the provider.");
        json.put("usage", usage);
        CostSummary cs = CostSummary.of(perResult);
        Map<String, Object> cost = new LinkedHashMap<>();
        cost.put("resultsWithCost", cs.total());
        cost.put("pricedResults", cs.priced());
        cost.put("unknownResults", cs.unknown());
        cost.put("interruptedAttemptsCost", "UNKNOWN (" + interrupted.size() + " attempts)");
        cost.put("pricedSumUsd", cs.pricedSumUsd());
        cost.put("meanPricedUsd", cs.meanPricedUsd());
        cost.put("unknownReasons", perResult.stream().filter(c -> !c.known())
                .collect(Collectors.groupingBy(CostResult::unknownReason, TreeMap::new, Collectors.counting())));
        cost.put("note", "Estimated from REPORTED usage of successful attempts only. The conservative upper bound "
                + "including retries, unknown usage and interrupted attempts is in the budget section.");
        json.put("cost", cost);
        json.put("budget", budget == null ? Map.of() : budget);

        json.put("outcomes", results.stream().collect(Collectors.groupingBy(
                r -> r.outcome() + (r.failureCode() == null ? "" : ":" + r.failureCode()),
                TreeMap::new, Collectors.counting())));
        json.put("interruptedAttempts", interrupted.stream().map(EvalKey::toString).toList());
        json.put("exhaustedUnits", plan.exhausted().stream().map(EvalKey.Unit::toString).toList());
        json.put("sessions", sessions(events));
        json.put("limitations", List.of(
                PROXY_NOTE,
                "No exactly-once guarantee: a crash between provider completion and the durable write can bill a "
                        + "call twice; such attempts are charged at their worst case in the budget.",
                "Provider retries happen inside the SDK; failed attempts' tokens are not reported.",
                "Unknown usage or price stays UNKNOWN and is excluded from priced sums.",
                "Latency is measured in-process; streaming sink delivery is not network delivery."));
        return new Report(json, markdown(json));
    }

    private static List<String> sessions(List<Map<String, Object>> events) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> e : events) {
            String type = (String) e.get("type");
            if (EventType.valueOf(type).runLevel()) {
                Map<String, Object> d = MiniJson.obj(e, "details");
                Object reason = d == null ? null : d.get("reason");
                out.add(type + (reason == null ? "" : ":" + reason) + "@" + e.get("at"));
            }
        }
        return out;
    }

    private static boolean verdict(Question q, RunResult r) {
        boolean found = Boolean.TRUE.equals(r.found());
        if (!q.answerable()) {
            return !found;
        }
        return AnswerMetrics.strictCorrect(found, r.citedPaths(), q.expectedOrAcceptable(),
                Boolean.TRUE.equals(r.mentionsAll()));
    }

    private static Map<String, Object> rate(int k, int n) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("k", k);
        m.put("n", n);
        if (n == 0) {
            m.put("rate", null);
            m.put("wilson95", null);
            return m;
        }
        double[] ci = AnswerMetrics.wilson95(k, n);
        m.put("rate", round((double) k / n));
        m.put("wilson95", List.of(round(ci[0]), round(ci[1])));
        return m;
    }

    private static BigDecimal mean(List<Double> values) {
        OptionalDouble d = values.stream().mapToDouble(Double::doubleValue).average();
        return d.isPresent() ? round(d.getAsDouble()) : null;
    }

    private static Map<String, Object> p50p95(List<Long> values) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("n", values.stream().filter(Objects::nonNull).count());
        m.put("p50", AnswerMetrics.percentile(values, 50));
        m.put("p95", AnswerMetrics.percentile(values, 95));
        return m;
    }

    private static BigDecimal round(double d) {
        return BigDecimal.valueOf(d).setScale(4, RoundingMode.HALF_UP);
    }

    @SuppressWarnings("unchecked")
    private static String markdown(Map<String, Object> j) {
        StringBuilder md = new StringBuilder();
        Map<String, Object> man = (Map<String, Object>) j.get("manifest");
        md.append("# Answer-quality eval: ").append(man.get("runId")).append(" (").append(j.get("label")).append(")\n\n");
        if ("EXPLORATORY".equals(j.get("label"))) {
            md.append("> Dirty working tree: exploratory numbers, not a reproducible baseline.\n\n");
        }
        md.append("> **").append(j.get("metricsLabel")).append("** ").append(PROXY_NOTE).append("\n\n");
        md.append("| Field | Value |\n|---|---|\n");
        for (String k : List.of("datasetVersion", "datasetSha256", "repoFullName", "repoSha", "mode", "repetitions",
                "appCommit", "dirtyWorkingTree", "dirtyDiffSha256", "chatModel", "embeddingModel",
                "pricingSnapshotId", "pricingSha256")) {
            md.append("| ").append(k).append(" | ").append(cell(man.get(k))).append(" |\n");
        }
        for (String[] s : new String[][]{{"coverage", "Coverage"},
                {"questionLevel", "Question-level, PROXY (Wilson 95% over questions)"},
                {"runLevel", "Run-level, PROXY (repetitions counted separately)"}, {"retrieval", "Retrieval (run-level)"},
                {"latency", "Latency (ms)"}, {"usage", "Usage"}, {"cost", "Estimated cost (USD)"},
                {"budget", "Budget (conservative upper bound)"}, {"outcomes", "Outcomes"}}) {
            md.append("\n## ").append(s[1]).append("\n\n| Metric | Value |\n|---|---|\n");
            ((Map<String, Object>) j.get(s[0])).forEach((k, v) ->
                    md.append("| ").append(k).append(" | ").append(cell(v)).append(" |\n"));
        }
        md.append("\n## Limitations\n\n");
        for (Object l : (List<Object>) j.get("limitations")) {
            md.append("- ").append(l).append('\n');
        }
        return md.toString();
    }

    private static String cell(Object v) {
        return String.valueOf(v).replace("|", "\\|").replace("\n", " ");
    }
}
