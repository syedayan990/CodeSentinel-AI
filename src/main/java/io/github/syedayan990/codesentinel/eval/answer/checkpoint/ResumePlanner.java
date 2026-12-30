package io.github.syedayan990.codesentinel.eval.answer.checkpoint;

import io.github.syedayan990.codesentinel.eval.answer.checkpoint.CheckpointStore.EventType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Decides what a (re)started run must do, from the checkpoint history and the planned units.
 *
 * Rules:
 * - A unit is done once one of its attempts has COMPLETED or FAILED (FAILED is a real
 *   result, not retried automatically).
 * - An attempt with STARTED but no terminal event was interrupted: it must be recorded as
 *   INTERRUPTED (kept in history), and the unit is retried with attempt + 1.
 * - A unit whose attempts reached maxAttempts without a result is EXHAUSTED and reported.
 * - Inconsistent history (terminal without STARTED, duplicate events, attempts out of order,
 *   a new attempt after COMPLETED/FAILED, or an attempt beyond maxAttempts) is corruption:
 *   planning stops.
 */
public final class ResumePlanner {

    public record Plan(
            List<EvalKey> markInterrupted,
            List<EvalKey> toRun,
            List<EvalKey.Unit> exhausted,
            int completedUnits,
            int failedUnits,
            List<EvalKey> interruptedHistory
    ) {
    }

    private ResumePlanner() {
    }

    /** Plan from the run's own manifest (planned units and attempt budget are pinned there). */
    public static Plan plan(List<Map<String, Object>> events, RunManifest manifest) {
        return plan(events, manifest.plannedUnits(), manifest.maxAttemptsPerUnit());
    }

    public static Plan plan(List<Map<String, Object>> events, List<EvalKey.Unit> plannedUnits, int maxAttempts) {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1");
        }
        Set<EvalKey.Unit> planned = new HashSet<>(plannedUnits);
        if (planned.size() != plannedUnits.size()) {
            throw new IllegalArgumentException("planned units contain duplicates");
        }

        Map<EvalKey, Boolean> started = new HashMap<>();
        Map<EvalKey, EventType> terminal = new HashMap<>();
        Map<EvalKey.Unit, Integer> maxAttemptSeen = new HashMap<>();
        List<EvalKey> interruptedHistory = new ArrayList<>();

        for (Map<String, Object> e : events) {
            EventType type = EventType.valueOf((String) e.get("type"));
            if (type.runLevel()) {
                continue;
            }
            EvalKey key = EvalKey.fromEvent(e);
            if (!planned.contains(key.unit())) {
                throw new IllegalStateException("Checkpoint has an unplanned unit " + key.unit());
            }
            if (type == EventType.STARTED) {
                if (key.attempt() > maxAttempts) {
                    throw new IllegalStateException("Attempt " + key.attempt() + " exceeds the budget of "
                            + maxAttempts + " for " + key.unit());
                }
                if (started.put(key, Boolean.TRUE) != null) {
                    throw new IllegalStateException("Duplicate STARTED for " + key);
                }
                int prev = maxAttemptSeen.getOrDefault(key.unit(), 0);
                if (key.attempt() != prev + 1) {
                    throw new IllegalStateException("Attempt out of order for " + key + " (previous " + prev + ")");
                }
                if (prev > 0) {
                    EventType prevEnd = terminal.get(key.unit().attempt(prev));
                    if (prevEnd == null) {
                        throw new IllegalStateException("New attempt started before attempt " + prev
                                + " was closed for " + key.unit());
                    }
                    if (prevEnd != EventType.INTERRUPTED) {
                        throw new IllegalStateException("New attempt started after the unit already ended with "
                                + prevEnd + " for " + key.unit());
                    }
                }
                maxAttemptSeen.put(key.unit(), key.attempt());
            } else {
                if (!started.containsKey(key)) {
                    throw new IllegalStateException(type + " without STARTED for " + key);
                }
                if (terminal.put(key, type) != null) {
                    throw new IllegalStateException("Duplicate terminal event for " + key);
                }
                if (type == EventType.INTERRUPTED) {
                    interruptedHistory.add(key);
                }
            }
        }

        List<EvalKey> markInterrupted = new ArrayList<>();
        List<EvalKey> toRun = new ArrayList<>();
        List<EvalKey.Unit> exhausted = new ArrayList<>();
        int completed = 0;
        int failed = 0;

        for (EvalKey.Unit unit : plannedUnits) {
            int last = maxAttemptSeen.getOrDefault(unit, 0);
            boolean done = false;
            for (int a = 1; a <= last; a++) {
                EventType t = terminal.get(unit.attempt(a));
                if (t == EventType.COMPLETED) {
                    completed++;
                    done = true;
                } else if (t == EventType.FAILED) {
                    failed++;
                    done = true;
                }
            }
            if (done) {
                continue;
            }
            if (last > 0 && !terminal.containsKey(unit.attempt(last))) {
                markInterrupted.add(unit.attempt(last));
            }
            if (last >= maxAttempts) {
                exhausted.add(unit);
            } else {
                toRun.add(unit.attempt(last + 1));
            }
        }
        return new Plan(List.copyOf(markInterrupted), List.copyOf(toRun), List.copyOf(exhausted), completed, failed,
                List.copyOf(interruptedHistory));
    }
}
