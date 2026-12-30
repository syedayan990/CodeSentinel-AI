package io.github.syedayan990.codesentinel.eval.answer;

import io.github.syedayan990.codesentinel.eval.answer.checkpoint.CheckpointStore;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.CheckpointStore.EventType;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.EvalKey;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.RunManifest;
import io.github.syedayan990.codesentinel.eval.answer.dataset.AnswerDataset;
import io.github.syedayan990.codesentinel.eval.answer.dataset.AnswerDataset.Question;
import io.github.syedayan990.codesentinel.eval.answer.json.MiniJson;
import io.github.syedayan990.codesentinel.eval.answer.pricing.PricingSnapshot;
import io.github.syedayan990.codesentinel.eval.answer.report.ReportBuilder;
import io.github.syedayan990.codesentinel.eval.answer.report.RunResult;
import io.github.syedayan990.codesentinel.rag.trace.UsageRecord;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.github.syedayan990.codesentinel.eval.answer.EvalFixtures.delete;
import static io.github.syedayan990.codesentinel.eval.answer.EvalFixtures.tempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatasetAndReportTest {

    static final String SHA = "3be767b4d6ebde5e331302c546d31a3e6884737c";
    static final String REPO = "test-owner/spring-petclinic";

    static Path datasetPath() {
        return Path.of("eval/answer/dataset-v1.json");
    }

    static String datasetText() throws Exception {
        return Files.readString(datasetPath(), StandardCharsets.UTF_8);
    }

    static AnswerDataset dataset() throws Exception {
        return AnswerDataset.parse(Files.readAllBytes(datasetPath()));
    }

    static Set<String> allFiles(AnswerDataset d) {
        Set<String> s = new HashSet<>();
        for (Question q : d.questions()) s.addAll(q.expectedOrAcceptable());
        return s;
    }

    @Test
    void shippedDatasetIsStructurallyValidWithTheApprovedDistribution() throws Exception {
        AnswerDataset d = dataset();
        assertEquals(List.of(), d.validate(null));
        assertEquals(List.of(), d.placeholderErrors());
        assertEquals(50, d.questions().size());
        Map<AnswerDataset.Category, Long> counts = new java.util.EnumMap<>(AnswerDataset.Category.class);
        d.questions().forEach(q -> counts.merge(q.category(), 1L, Long::sum));
        assertEquals(Map.of(AnswerDataset.Category.LOOKUP, 10L, AnswerDataset.Category.CONCEPT, 12L,
                AnswerDataset.Category.FLOW, 8L, AnswerDataset.Category.HINGLISH, 6L,
                AnswerDataset.Category.UNANSWERABLE, 14L), counts);
        assertTrue(d.questions().stream().filter(q -> q.unanswerableKind() == AnswerDataset.UnanswerableKind.NEAR_MISS)
                .count() >= 10);
        assertEquals(10, d.questions().stream().filter(q -> q.split() == AnswerDataset.Split.HOLDOUT).count());
        assertEquals(SHA, d.commitSha());
        assertEquals("spring-projects/spring-petclinic", d.sourceRepository());
    }

    @Test
    void runIdentityMustBeExplicitAndMatchTheIndexedRepository() throws Exception {
        AnswerDataset d = dataset();
        assertEquals(List.of(), d.validateForRun(allFiles(d), REPO, REPO, SHA));
        // not configured: never guessed
        assertTrue(d.validateForRun(allFiles(d), null, REPO, SHA).stream()
                .anyMatch(e -> e.contains("must be set explicitly")));
        assertTrue(d.validateForRun(allFiles(d), "<YOUR-GITHUB-USERNAME>/spring-petclinic", REPO, SHA).stream()
                .anyMatch(e -> e.contains("must be set explicitly")));
        assertTrue(d.validateForRun(allFiles(d), "someone-else/spring-petclinic", REPO, SHA).stream()
                .anyMatch(e -> e.contains("!= indexed repository")));
        assertTrue(d.validateForRun(allFiles(d), REPO, REPO, "0".repeat(40)).stream()
                .anyMatch(e -> e.contains("!= indexed commit")));
        Set<String> missingOne = new HashSet<>(allFiles(d));
        missingOne.remove(d.questions().get(0).expectedFiles().get(0));
        assertTrue(d.validateForRun(missingOne, REPO, REPO, SHA).stream().anyMatch(e -> e.contains("not indexed")));
        assertThrows(IllegalArgumentException.class, () -> d.validateForRun(null, REPO, REPO, SHA));
    }

    @Test
    void placeholdersAndDuplicateIdsAreRejected() throws Exception {
        String placeholder = datasetText().replaceFirst("\"commitSha\": \"[0-9a-f]+\"", "\"commitSha\": \"<FILL-SHA>\"");
        assertFalse(AnswerDataset.parse(placeholder.getBytes(StandardCharsets.UTF_8)).placeholderErrors().isEmpty());
        String broken = datasetText().replaceFirst("\"id\": \"L02\"", "\"id\": \"L01\"");
        assertTrue(AnswerDataset.parse(broken.getBytes(StandardCharsets.UTF_8)).validate(null).stream()
                .anyMatch(e -> e.contains("duplicate id")));
    }

    // ------------------------------------------------------------ report

    private static final String PRICES = """
            {"snapshotId":"test-2026-01","effectiveDate":"2026-01-01","retrievedDate":"2026-01-01","tier":"Standard",
             "sourceUrls":["https://example.invalid/p"],
             "currency":"USD","models":{"chat-x":{"inputPerMillion":1,"cachedInputPerMillion":0.5,"outputPerMillion":2},
             "embed-x":{"inputPerMillion":0.02,"outputPerMillion":0}}}
            """;

    private static RunResult run(Question q, int rep, int attempt, String outcome, boolean found, boolean cite,
                                 Integer cached) {
        boolean evaluated = !"FAILED".equals(outcome);
        boolean chat = found || "FAILED".equals(outcome);
        List<String> cited = cite ? List.of(q.expectedFiles().get(0)) : List.of();
        return new RunResult(q.id(), rep, "BLOCKING", attempt, outcome, evaluated ? null : "LLM_UNAVAILABLE",
                evaluated ? found : null, evaluated && found, evaluated && found ? "GROUNDED" : null, chat, "VECTOR",
                q.expectedFiles(), q.expectedFiles(), cited, List.of(), evaluated,
                Map.of("EMBEDDING", 40L, "MODEL", 900L), 1000L + rep, null, null, null, null,
                found ? UsageRecord.chat(2000, 300, cached, null)
                        : chat ? UsageRecord.missing() : UsageRecord.notApplicable(),
                UsageRecord.embedding(15), found ? "chat-x" : null, "embed-x", chat ? 1 : 0, 1,
                chat ? 3000L : null, 40L, chat ? 1 : null, 1, 0);
    }

    private static RunManifest manifest(AnswerDataset d, PricingSnapshot p, List<String> ids, int reps, String mode,
                                        boolean dirty) {
        return new RunManifest(RunManifest.SCHEMA_VERSION, "run-t", d.version(), d.sha256(), d.questions().size(),
                REPO, d.commitSha(), "1".repeat(40), dirty, dirty ? "d".repeat(64) : null,
                "chat-x", "embed-x", p.snapshotId(), p.contentSha256(), 100, "5", 2, 20000, 1000, 2000,
                mode, reps, 2, ids, EvalFixtures.settings());
    }

    private static void unit(CheckpointStore s, RunResult r) throws Exception {
        EvalKey k = new EvalKey(r.questionId(), r.repetition(), r.mode(), r.attempt());
        s.append(EventType.STARTED, k, null);
        s.append(r.evaluated() ? EventType.COMPLETED : EventType.FAILED, k, r.toMap());
    }

    @Test
    void reportShowsFullCoverageKeepsInterruptedHistoryAndSeparatesQuestionAndRunLevel() throws Exception {
        AnswerDataset d = dataset();
        PricingSnapshot p = PricingAndJsonTest.parse(PRICES);
        Question a1 = d.questions().get(0);
        Question a2 = d.questions().get(1);
        Question a3 = d.questions().get(2);
        Question un = d.questions().stream().filter(q -> !q.answerable()).findFirst().orElseThrow();
        RunManifest m = manifest(d, p, List.of(a1.id(), a2.id(), a3.id(), un.id()), 3, "BLOCKING", true);

        Path dir = tempDir();
        try (CheckpointStore s = CheckpointStore.open(dir, m)) {
            s.beginSession();
            // a1 rep1: interrupted once, then completed on attempt 2 -> history must keep the interruption
            s.append(EventType.STARTED, new EvalKey(a1.id(), 1, "BLOCKING", 1), null);
            s.append(EventType.INTERRUPTED, new EvalKey(a1.id(), 1, "BLOCKING", 1), Map.of("outcome", "INTERRUPTED"));
            unit(s, run(a1, 1, 2, "COMPLETED", true, true, 0));
            unit(s, run(a1, 2, 1, "COMPLETED", true, true, null));   // cached unknown -> cost UNKNOWN
            unit(s, run(a1, 3, 1, "COMPLETED", true, false, 0));
            unit(s, run(a2, 1, 1, "FAILED", false, false, 0));
            for (int rep = 1; rep <= 3; rep++) {
                unit(s, run(un, rep, 1, "NOT_CALLED", false, false, 0));
            }
            // a2 rep2: dangling (process died) ; a3 never attempted
            s.append(EventType.STARTED, new EvalKey(a2.id(), 2, "BLOCKING", 1), null);

            ReportBuilder.Report rep = ReportBuilder.build(m, d, p, s.events(), Map.of("spent", "x"), Map.of("os", "test"));

            Map<String, Object> cov = map(rep.json(), "coverage");
            assertEquals(50, cov.get("datasetQuestions"));
            assertEquals(4, cov.get("plannedQuestions"));
            assertEquals(12, cov.get("plannedUnits"));
            assertEquals(6, cov.get("completedUnits"));
            assertEquals(1, cov.get("failedUnits"));
            assertEquals(2, cov.get("interruptedAttempts"));       // history (a1) + dangling (a2 rep2)
            assertEquals(0, cov.get("exhaustedUnits"));
            assertEquals(1, cov.get("pendingRetryUnits"));          // a2 rep2
            assertEquals(4, cov.get("unattemptedUnits"));           // a2 rep3 + a3 x3
            assertEquals(2, cov.get("questionsFullyEvaluated"));
            assertEquals(2, cov.get("questionsNotEvaluated"));

            Map<String, Object> ql = map(rep.json(), "questionLevel");
            Map<String, Object> evaluatedOnly = map(ql, "strictProxyEvaluatedQuestions");
            assertEquals(1, evaluatedOnly.get("n"));
            assertEquals(1, evaluatedOnly.get("k"));
            Map<String, Object> conservative = map(ql, "strictProxyPlannedQuestionsConservative");
            assertEquals(3, conservative.get("n"));
            assertEquals(1, conservative.get("k"));
            assertTrue(String.valueOf(ql.get("note")).contains("PROXY"));
            assertEquals(1, map(ql, "correctNotFoundPlannedQuestionsConservative").get("k"));

            Map<String, Object> rl = map(rep.json(), "runLevel");
            assertEquals(6, rl.get("evaluatedRuns"));
            assertEquals(2, map(rl, "strictProxyRuns").get("k"));   // a1 rep1, rep2 cite; rep3 does not
            assertEquals(3, map(rl, "strictProxyRuns").get("n"));
            assertTrue(String.valueOf(rl.get("note")).contains("NOT independent"));

            Map<String, Object> cost = map(rep.json(), "cost");
            assertEquals(2, cost.get("unknownResults"));            // cached unknown + failed (usage missing)
            assertTrue(String.valueOf(cost.get("interruptedAttemptsCost")).startsWith("UNKNOWN (2"));
            assertEquals(List.of(new EvalKey(a1.id(), 1, "BLOCKING", 1).toString(),
                    new EvalKey(a2.id(), 2, "BLOCKING", 1).toString()), rep.json().get("interruptedAttempts"));
            assertEquals("PROXY (deterministic lexical checks; not semantic correctness)", rep.json().get("metricsLabel"));

            String everything = MiniJson.write(rep.json()) + rep.markdown();
            for (Question q : d.questions()) {
                assertFalse(everything.contains(q.question()), "question text leaked: " + q.id());
                for (String fact : q.expectedFacts()) {
                    assertFalse(everything.contains(fact), "expected fact leaked: " + q.id());
                }
            }
            assertFalse(everything.contains("userId") || everything.contains("repoId"));
            assertTrue(rep.markdown().contains("EXPLORATORY") && rep.markdown().contains("PROXY"));
        } finally {
            delete(dir);
        }
    }

    @Test
    void reportRejectsAnotherDatasetOrPricingFile() throws Exception {
        AnswerDataset d = dataset();
        PricingSnapshot p = PricingAndJsonTest.parse(PRICES);
        RunManifest m = manifest(d, p, List.of(d.questions().get(0).id()), 1, "STREAM", false);
        PricingSnapshot edited = PricingAndJsonTest.parse(PRICES.replace("\"outputPerMillion\":2", "\"outputPerMillion\":3"));
        assertThrows(IllegalArgumentException.class, () -> ReportBuilder.build(m, d, edited, List.of(), null, null));
        AnswerDataset other = AnswerDataset.parse((datasetText() + " ").getBytes(StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class, () -> ReportBuilder.build(m, other, p, List.of(), null, null));
        assertEquals("BASELINE_CANDIDATE", ReportBuilder.build(m, d, p, List.of(), null, null).json().get("label"));
    }

    @Test
    void runResultRoundTripsThroughCheckpointJsonAndRejectsInconsistentUsage() throws Exception {
        Question q = dataset().questions().get(0);
        RunResult r = run(q, 2, 1, "COMPLETED", true, true, null);
        assertEquals(r, RunResult.fromMap(MiniJson.parseObject(MiniJson.write(r.toMap()))));
        Map<String, Object> bad = new java.util.LinkedHashMap<>(MiniJson.parseObject(MiniJson.write(r.toMap())));
        bad.put("chatLogicalCalls", java.math.BigDecimal.ZERO);     // usage REPORTED without a call
        assertThrows(IllegalArgumentException.class, () -> RunResult.fromMap(bad));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, Object> m, String key) {
        return (Map<String, Object>) m.get(key);
    }
}
