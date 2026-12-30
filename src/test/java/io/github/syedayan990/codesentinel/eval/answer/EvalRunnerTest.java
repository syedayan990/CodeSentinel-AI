package io.github.syedayan990.codesentinel.eval.answer;

import io.github.syedayan990.codesentinel.eval.answer.budget.BudgetGuard;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.CheckpointStore;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.CheckpointStore.EventType;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.EvalKey;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.RunManifest;
import io.github.syedayan990.codesentinel.eval.answer.dataset.AnswerDataset;
import io.github.syedayan990.codesentinel.eval.answer.json.MiniJson;
import io.github.syedayan990.codesentinel.eval.answer.pricing.PricingSnapshot;
import io.github.syedayan990.codesentinel.eval.answer.report.ReportBuilder;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.CallKind;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static io.github.syedayan990.codesentinel.eval.answer.EvalFixtures.completed;
import static io.github.syedayan990.codesentinel.eval.answer.EvalFixtures.delete;
import static io.github.syedayan990.codesentinel.eval.answer.EvalFixtures.tempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The harness orchestration end to end with a fake executor: no network, database or Redis. */
class EvalRunnerTest {

    private static final PricingSnapshot PRICES = PricingAndJsonTest.parse(PricingAndJsonTest.SNAPSHOT);

    private static AnswerDataset dataset() throws Exception {
        return DatasetAndReportTest.dataset();
    }

    private static RunManifest manifest(AnswerDataset d, String maxUsd) {
        List<String> ids = d.questions().subList(0, 3).stream().map(AnswerDataset.Question::id).toList();
        return new RunManifest(RunManifest.SCHEMA_VERSION, "run-e", d.version(), d.sha256(), d.questions().size(),
                "someone/spring-petclinic", d.commitSha(), EvalFixtures.APP_COMMIT, true, EvalFixtures.SHA_D,
                "chat-model", "embed-model", PRICES.snapshotId(), PRICES.contentSha256(),
                100, maxUsd, 2, 20_000, 1000, 2_000, "BLOCKING", 1, 3, ids, EvalFixtures.settings());
    }

    private static BudgetGuard guard(RunManifest m) {
        return new BudgetGuard(new BudgetGuard.Limits(m.maxLogicalCalls(), new BigDecimal(m.maxEstimatedUsd())),
                new BudgetGuard.CallBounds(m.chatModel(), m.maxChatInputTokens(), m.maxChatOutputTokens(),
                        m.embeddingModel(), m.maxEmbeddingInputTokens(), m.maxHttpAttemptsPerLogicalCall()), PRICES);
    }

    /** Behaves like the real executor: the trace asks the budget before each paid call. */
    private static EvalRunner.UnitExecutor fake(AtomicInteger providerCalls, String failOnQuestion) {
        return (key, q, veto) -> {
            if (key.questionId().equals(failOnQuestion) && key.attempt() == 1) {
                throw new IllegalStateException("harness bug");
            }
            veto.beforeCall(CallKind.EMBEDDING, 30);
            providerCalls.incrementAndGet();
            veto.beforeCall(CallKind.CHAT, 1500);
            providerCalls.incrementAndGet();
            return completed(key, true, List.of(q.expectedFiles().get(0)), true);
        };
    }

    private static List<String> types(CheckpointStore s) {
        return s.events().stream().map(e -> (String) e.get("type")).toList();
    }

    @Test
    void completeRunWritesOrderedEventsAndAReportFromTheCheckpoint() throws Exception {
        AnswerDataset d = dataset();
        RunManifest m = manifest(d, "1");
        Path dir = tempDir();
        try (CheckpointStore s = CheckpointStore.open(dir, m)) {
            AtomicInteger calls = new AtomicInteger();
            EvalRunner.SessionResult r = EvalRunner.run(s, d, guard(m), fake(calls, null), 0);
            assertEquals("COMPLETED", r.stopReason());
            assertEquals(3, r.unitsRun());
            assertEquals(6, calls.get());
            assertEquals(List.of("RUN_STARTED", "STARTED", "COMPLETED", "STARTED", "COMPLETED", "STARTED", "COMPLETED",
                    "RUN_STOPPED"), types(s));
            ReportBuilder.Report rep = ReportBuilder.build(m, d, PRICES, s.events(), Map.of(), Map.of());
            @SuppressWarnings("unchecked")
            Map<String, Object> cov = (Map<String, Object>) rep.json().get("coverage");
            assertEquals(3, cov.get("completedUnits"));
            assertEquals(0, cov.get("interruptedAttempts"));
        } finally {
            delete(dir);
        }
    }

    @Test
    void harnessErrorIsInterruptedAndTheNextSessionRetriesWithRestoredBudget() throws Exception {
        AnswerDataset d = dataset();
        RunManifest m = manifest(d, "1");
        String second = m.plannedQuestionIds().get(1);
        Path dir = tempDir();
        try {
            try (CheckpointStore s = CheckpointStore.open(dir, m)) {
                assertThrows(IllegalStateException.class,
                        () -> EvalRunner.run(s, d, guard(m), fake(new AtomicInteger(), second), 0));
                assertEquals(List.of("RUN_STARTED", "STARTED", "COMPLETED", "STARTED", "INTERRUPTED", "RUN_STOPPED"),
                        types(s));
            }
            try (CheckpointStore s = CheckpointStore.open(dir, m)) {
                BudgetGuard g = guard(m);
                EvalRunner.SessionResult r = EvalRunner.run(s, d, g, fake(new AtomicInteger(), second), 0);
                assertEquals("COMPLETED", r.stopReason());
                assertEquals(List.of(new EvalKey(second, 1, "BLOCKING", 2), new EvalKey(m.plannedQuestionIds().get(2),
                        1, "BLOCKING", 1)), r.initialPlan().toRun());
                // restored: unit 1 actual + interrupted unit at worst case; plus two new actual units
                assertEquals(0, new BigDecimal("0.1044806").compareTo(g.spentUsdUpperBound()), g.spentUsdUpperBound().toString());
                assertEquals(8, g.spentLogicalCalls());
                ReportBuilder.Report rep = ReportBuilder.build(m, d, PRICES, s.events(), g.summary(), Map.of());
                @SuppressWarnings("unchecked")
                Map<String, Object> cov = (Map<String, Object>) rep.json().get("coverage");
                assertEquals(3, cov.get("completedUnits"));
                assertEquals(1, cov.get("interruptedAttempts"));   // kept after the successful retry
            }
        } finally {
            delete(dir);
        }
    }

    @Test
    void danglingAttemptIsMarkedInterruptedOnResumeAndChargedOnce() throws Exception {
        AnswerDataset d = dataset();
        RunManifest m = manifest(d, "1");
        String first = m.plannedQuestionIds().get(0);
        Path dir = tempDir();
        try {
            try (CheckpointStore s = CheckpointStore.open(dir, m)) {    // the process "dies" mid-unit
                s.beginSession();
                s.append(EventType.STARTED, new EvalKey(first, 1, "BLOCKING", 1), null);
            }
            try (CheckpointStore s = CheckpointStore.open(dir, m)) {
                BudgetGuard g = guard(m);
                EvalRunner.run(s, d, g, fake(new AtomicInteger(), null), 0);
                Map<String, Object> marked = s.events().get(3);
                assertEquals("INTERRUPTED", marked.get("type"));
                assertEquals("DANGLING_ON_RESUME", MiniJson.obj(marked, "result").get("reason"));
                // worst case once (0.09608) + three actual units (3 x 0.0028002)
                assertEquals(0, new BigDecimal("0.1044806").compareTo(g.spentUsdUpperBound()), g.spentUsdUpperBound().toString());
            }
        } finally {
            delete(dir);
        }
    }

    @Test
    void budgetStopsBeforeAUnitThatCouldExceedItAndStaysStoppedOnResume() throws Exception {
        AnswerDataset d = dataset();
        RunManifest m = manifest(d, "0.1");   // room for the unit worst case (0.09608) twice-ish only
        Path dir = tempDir();
        try {
            AtomicInteger calls = new AtomicInteger();
            try (CheckpointStore s = CheckpointStore.open(dir, m)) {
                EvalRunner.SessionResult r = EvalRunner.run(s, d, guard(m), fake(calls, null), 0);
                assertEquals("STOP_COST_BUDGET", r.stopReason());
                assertEquals(2, r.unitsRun());
                Map<String, Object> stop = s.events().get(s.events().size() - 1);
                assertEquals("RUN_STOPPED", stop.get("type"));
                assertEquals("STOP_COST_BUDGET", MiniJson.obj(stop, "details").get("reason"));
            }
            try (CheckpointStore s = CheckpointStore.open(dir, m)) {
                EvalRunner.SessionResult r = EvalRunner.run(s, d, guard(m), fake(calls, null), 0);
                assertEquals("STOP_COST_BUDGET", r.stopReason());
                assertEquals(0, r.unitsRun());
            }
            assertEquals(4, calls.get());   // no paid call after the budget stop
        } finally {
            delete(dir);
        }
    }
}
