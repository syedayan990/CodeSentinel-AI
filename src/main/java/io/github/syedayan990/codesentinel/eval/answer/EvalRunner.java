package io.github.syedayan990.codesentinel.eval.answer;

import io.github.syedayan990.codesentinel.eval.answer.budget.BudgetGuard;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.CheckpointStore;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.CheckpointStore.EventType;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.EvalKey;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.ResumePlanner;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.RunManifest;
import io.github.syedayan990.codesentinel.eval.answer.dataset.AnswerDataset;
import io.github.syedayan990.codesentinel.eval.answer.report.RunResult;
import io.github.syedayan990.codesentinel.rag.trace.RecordingRagTrace.PreCallListener;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Drives one session of an evaluation run over an open {@link CheckpointStore}:
 * <ol>
 *   <li>plan from history (validates unit ordering before anything is written);</li>
 *   <li>restore the budget from history, exactly once;</li>
 *   <li>write RUN_STARTED / RUN_RESUMED;</li>
 *   <li>record dangling attempts as INTERRUPTED (kept forever in history);</li>
 *   <li>for each unit: budget check, durable STARTED, reservation, execution with the
 *       per-invocation veto, durable COMPLETED/FAILED, settle;</li>
 *   <li>RUN_STOPPED with the reason (COMPLETED or the budget decision).</li>
 * </ol>
 * The executor returns a {@link RunResult} for every provider/RAG outcome; if it throws (a
 * harness bug), the attempt is recorded as INTERRUPTED, charged at its worst case, the session
 * is stopped with HARNESS_ERROR and the exception is rethrown.
 */
public final class EvalRunner {

    /** Executes one unit attempt. Must not leak answer/prompt text into the result. */
    @FunctionalInterface
    public interface UnitExecutor {
        RunResult execute(EvalKey key, AnswerDataset.Question question, PreCallListener budgetVeto) throws Exception;
    }

    public record SessionResult(String stopReason, int unitsRun, ResumePlanner.Plan initialPlan) {
    }

    private EvalRunner() {
    }

    public static SessionResult run(CheckpointStore store, AnswerDataset dataset, BudgetGuard guard,
                                    UnitExecutor executor, long pauseMillis) throws Exception {
        RunManifest manifest = store.manifest();
        if (!manifest.datasetSha256().equals(dataset.sha256())) {
            throw new IllegalStateException("Dataset bytes changed since the manifest was pinned");
        }
        Map<String, AnswerDataset.Question> byId = new HashMap<>();
        dataset.questions().forEach(q -> byId.put(q.id(), q));

        ResumePlanner.Plan plan = ResumePlanner.plan(store.loadedEvents(), manifest);
        guard.restoreFrom(store.loadedEvents());
        store.beginSession();

        for (EvalKey k : plan.markInterrupted()) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("outcome", "INTERRUPTED");
            p.put("reason", "DANGLING_ON_RESUME");
            store.append(EventType.INTERRUPTED, k, p);
        }

        int ran = 0;
        for (EvalKey k : plan.toRun()) {
            BudgetGuard.Decision d = guard.checkUnit();
            if (d != BudgetGuard.Decision.ALLOW) {
                store.stopSession(d.name(), guard.summary());
                return new SessionResult(d.name(), ran, plan);
            }
            AnswerDataset.Question q = byId.get(k.questionId());
            if (q == null) {
                throw new IllegalStateException("Planned question " + k.questionId() + " is not in the dataset");
            }
            store.append(EventType.STARTED, k, Map.of("reservedUsd", guard.worstCaseUnitUsd()));
            BudgetGuard.Reservation res = guard.reserveUnit();
            RunResult r;
            try {
                r = executor.execute(k, q, guard.listener(res));
            } catch (Exception | Error e) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("outcome", "INTERRUPTED");
                p.put("reason", "HARNESS_ERROR");
                p.put("errorType", e.getClass().getSimpleName());
                store.append(EventType.INTERRUPTED, k, p);
                guard.settleUnknown(res);
                store.stopSession("HARNESS_ERROR", guard.summary());
                throw e;
            }
            if (!r.questionId().equals(k.questionId()) || r.repetition() != k.repetition()
                    || !r.mode().equals(k.mode()) || r.attempt() != k.attempt()) {
                throw new IllegalStateException("Executor returned a result for another key: " + k);
            }
            store.append(r.evaluated() ? EventType.COMPLETED : EventType.FAILED, k, r.toMap());
            guard.settle(res, r);
            ran++;
            if (guard.stopDecision() != null) {
                String reason = guard.stopDecision().name();
                store.stopSession(reason, guard.summary());
                return new SessionResult(reason, ran, plan);
            }
            if (pauseMillis > 0) {
                Thread.sleep(pauseMillis);
            }
        }
        store.stopSession("COMPLETED", guard.summary());
        return new SessionResult("COMPLETED", ran, plan);
    }
}
