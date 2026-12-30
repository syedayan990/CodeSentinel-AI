package io.github.syedayan990.codesentinel.eval.answer;

import io.github.syedayan990.codesentinel.eval.answer.checkpoint.CheckpointStore;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.CheckpointStore.EventType;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.EvalKey;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.ResumePlanner;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.ResumePlanner.Plan;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.RunManifest;
import io.github.syedayan990.codesentinel.eval.answer.json.MiniJson;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

import static io.github.syedayan990.codesentinel.eval.answer.EvalFixtures.delete;
import static io.github.syedayan990.codesentinel.eval.answer.EvalFixtures.manifest;
import static io.github.syedayan990.codesentinel.eval.answer.EvalFixtures.tempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CheckpointResumeTest {

    private static EvalKey key(String q, int attempt) {
        return new EvalKey(q, 1, "BLOCKING", attempt);
    }

    @Test
    void sessionsWriteRunEventsAndReload() throws Exception {
        Path dir = tempDir();
        try {
            try (CheckpointStore s = CheckpointStore.open(dir, manifest())) {
                assertThrows(IllegalStateException.class, () -> s.append(EventType.STARTED, key("q01", 1), null));
                s.beginSession();
                s.append(EventType.STARTED, key("q01", 1), null);
                s.append(EventType.COMPLETED, key("q01", 1), Map.of("outcome", "COMPLETED"));
                s.stopSession("COMPLETED", null);
                assertThrows(IllegalArgumentException.class, () -> s.append(EventType.RUN_STOPPED, key("q01", 1), null));
                assertEquals(4, s.events().size());
            }
            try (CheckpointStore s = CheckpointStore.open(dir, manifest())) {
                assertEquals(4, s.loadedEvents().size());
                assertEquals("RUN_STARTED", s.loadedEvents().get(0).get("type"));
                assertEquals("RUN_STOPPED", s.loadedEvents().get(3).get("type"));
                s.beginSession();
            }
            try (CheckpointStore s = CheckpointStore.open(dir, manifest())) {
                assertEquals("RUN_RESUMED", s.loadedEvents().get(4).get("type"));
            }
        } finally {
            delete(dir);
        }
    }

    @Test
    void stoppedSessionAcceptsNoFurtherEventsAndNoSecondStop() throws Exception {
        Path dir = tempDir();
        try (CheckpointStore s = CheckpointStore.open(dir, manifest())) {
            s.beginSession();
            s.stopSession("COMPLETED", null);
            assertThrows(IllegalStateException.class, () -> s.append(EventType.STARTED, key("q01", 1), null));
            assertThrows(IllegalStateException.class, () -> s.stopSession("COMPLETED", null));
            assertThrows(IllegalStateException.class, s::beginSession);
        } finally {
            delete(dir);
        }
    }

    private static String line(String type, String q, Integer attempt) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("schemaVersion", RunManifest.SCHEMA_VERSION);
        e.put("runId", "run-1");
        e.put("datasetSha256", EvalFixtures.SHA_A);
        e.put("type", type);
        if (q != null) {
            e.put("questionId", q);
            e.put("repetition", 1);
            e.put("mode", "BLOCKING");
            e.put("attempt", attempt);
        }
        e.put("at", "2026-01-01T00:00:00Z");
        return MiniJson.write(e) + "\n";
    }

    private static void assertHistoryRejected(String... lines) throws Exception {
        Path dir = tempDir();
        try {
            CheckpointStore.open(dir, manifest()).close();   // writes the manifest
            Files.writeString(dir.resolve("events.jsonl"), String.join("", lines), StandardCharsets.UTF_8);
            assertThrows(IllegalStateException.class, () -> CheckpointStore.open(dir, manifest()));
            // The lock was released: a valid history still opens.
            Files.writeString(dir.resolve("events.jsonl"), line("RUN_STARTED", null, null), StandardCharsets.UTF_8);
            CheckpointStore.open(dir, manifest()).close();
        } finally {
            delete(dir);
        }
    }

    @Test
    void invalidLifecycleOrderIsCorruption() throws Exception {
        // must begin with RUN_STARTED
        assertHistoryRejected(line("RUN_RESUMED", null, null));
        assertHistoryRejected(line("STARTED", "q01", 1));
        // second RUN_STARTED
        assertHistoryRejected(line("RUN_STARTED", null, null), line("RUN_STARTED", null, null));
        // duplicate terminal event of a session
        assertHistoryRejected(line("RUN_STARTED", null, null), line("RUN_STOPPED", null, null),
                line("RUN_STOPPED", null, null));
        // unit event after a stopped session without RUN_RESUMED
        assertHistoryRejected(line("RUN_STARTED", null, null), line("RUN_STOPPED", null, null),
                line("STARTED", "q01", 1));
        // a foreign run id
        assertHistoryRejected(line("RUN_STARTED", null, null).replace("run-1", "run-2"));
    }

    @Test
    void crashedSessionWithoutStopMayResume() throws Exception {
        Path dir = tempDir();
        try {
            CheckpointStore.open(dir, manifest()).close();
            Files.writeString(dir.resolve("events.jsonl"), line("RUN_STARTED", null, null)
                    + line("STARTED", "q01", 1) + line("RUN_RESUMED", null, null), StandardCharsets.UTF_8);
            try (CheckpointStore s = CheckpointStore.open(dir, manifest())) {
                s.beginSession();
                assertEquals("RUN_RESUMED", s.events().get(3).get("type"));
            }
        } finally {
            delete(dir);
        }
    }

    @Test
    void cutsTornTailAndReportsIt() throws Exception {
        Path dir = tempDir();
        try {
            try (CheckpointStore s = CheckpointStore.open(dir, manifest())) {
                s.beginSession();
                s.append(EventType.STARTED, key("q01", 1), null);
            }
            Files.writeString(dir.resolve("events.jsonl"), "{\"schemaVersion\":3,\"runId\":\"run-1\",\"ty",
                    StandardCharsets.UTF_8, StandardOpenOption.APPEND);
            try (CheckpointStore s = CheckpointStore.open(dir, manifest())) {
                assertEquals(2, s.loadedEvents().size());
                assertTrue(s.recoveredTornBytes() > 0);
                s.beginSession();
                Plan p = ResumePlanner.plan(s.loadedEvents(), s.manifest());
                assertEquals(List.of(key("q01", 1)), p.markInterrupted());
                s.append(EventType.INTERRUPTED, key("q01", 1), null);
            }
        } finally {
            delete(dir);
        }
    }

    @Test
    void corruptCompleteLineStopsTheRunAndReleasesTheLock() throws Exception {
        Path dir = tempDir();
        try {
            try (CheckpointStore s = CheckpointStore.open(dir, manifest())) {
                s.beginSession();
            }
            Files.writeString(dir.resolve("events.jsonl"), "not json\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
            assertThrows(IllegalStateException.class, () -> CheckpointStore.open(dir, manifest()));
            List<String> lines = new ArrayList<>(Files.readAllLines(dir.resolve("events.jsonl")));
            lines.remove(lines.size() - 1);
            Files.write(dir.resolve("events.jsonl"), (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
            try (CheckpointStore reopened = CheckpointStore.open(dir, manifest())) {
                assertEquals(1, reopened.loadedEvents().size());
            }
        } finally {
            delete(dir);
        }
    }

    @SuppressWarnings("unchecked")
    private static RunManifest with(UnaryOperator<Map<String, Object>> change) {
        Map<String, Object> m = MiniJson.parseObject(MiniJson.write(manifest().toMap()));
        m = new LinkedHashMap<>(m);
        m.put("settings", new TreeMap<>((Map<String, Object>) m.get("settings")));
        change.apply(m);
        return RunManifest.fromMap(MiniJson.parseObject(MiniJson.write(m)));
    }

    @SuppressWarnings("unchecked")
    private static RunManifest withSetting(String k, String v) {
        return with(m -> {
            ((Map<String, Object>) m.get("settings")).put(k, v);
            return m;
        });
    }

    @Test
    void everyPinnedFieldBlocksResume() throws Exception {
        Map<String, RunManifest> variants = new LinkedHashMap<>();
        variants.put("appCommit", with(m -> { m.put("appCommit", "2222222222222222222222222222222222222222"); return m; }));
        variants.put("dirtyDiffSha256", with(m -> { m.put("dirtyDiffSha256", "e".repeat(64)); return m; }));
        variants.put("dirtyWorkingTree", with(m -> { m.put("dirtyWorkingTree", false); m.put("dirtyDiffSha256", null); return m; }));
        variants.put("datasetSha256", with(m -> { m.put("datasetSha256", "c".repeat(64)); return m; }));
        variants.put("repoFullName", with(m -> { m.put("repoFullName", "other/spring-petclinic"); return m; }));
        variants.put("repoSha", with(m -> { m.put("repoSha", "4".repeat(40)); return m; }));
        variants.put("chatModel", with(m -> { m.put("chatModel", "other-model"); return m; }));
        variants.put("embeddingModel", with(m -> { m.put("embeddingModel", "other-embed"); return m; }));
        variants.put("pricingSnapshotId", with(m -> { m.put("pricingSnapshotId", "x"); return m; }));
        variants.put("pricingSha256", with(m -> { m.put("pricingSha256", "f".repeat(64)); return m; }));
        variants.put("maxLogicalCalls", with(m -> { m.put("maxLogicalCalls", new BigDecimal(200)); return m; }));
        variants.put("maxEstimatedUsd", with(m -> { m.put("maxEstimatedUsd", "2.00"); return m; }));
        variants.put("maxHttpAttemptsPerLogicalCall", with(m -> { m.put("maxHttpAttemptsPerLogicalCall", new BigDecimal(3)); return m; }));
        variants.put("maxChatInputTokens", with(m -> { m.put("maxChatInputTokens", new BigDecimal(30000)); return m; }));
        variants.put("maxChatOutputTokens", with(m -> { m.put("maxChatOutputTokens", new BigDecimal(2000)); return m; }));
        variants.put("maxEmbeddingInputTokens", with(m -> { m.put("maxEmbeddingInputTokens", new BigDecimal(3000)); return m; }));
        variants.put("mode", with(m -> { m.put("mode", "STREAM"); return m; }));
        variants.put("plannedQuestionIds", with(m -> { m.put("plannedQuestionIds", List.of("q01", "q02")); return m; }));
        variants.put("repetitions", with(m -> { m.put("repetitions", new BigDecimal(3)); return m; }));
        variants.put("maxAttemptsPerUnit", with(m -> { m.put("maxAttemptsPerUnit", new BigDecimal(2)); return m; }));
        variants.put("settings.chat.maxRetries", withSetting("chat.maxRetries", "2"));
        variants.put("settings.chat.timeout", withSetting("chat.timeout", "PT1M"));
        variants.put("settings.newSetting", withSetting("newSetting", "x"));
        Path dir = tempDir();
        try {
            CheckpointStore.open(dir, manifest()).close();
            for (Map.Entry<String, RunManifest> v : variants.entrySet()) {
                IllegalStateException ex = assertThrows(IllegalStateException.class,
                        () -> CheckpointStore.open(dir, v.getValue()), v.getKey());
                assertTrue(ex.getMessage().contains(v.getKey()), v.getKey() + " -> " + ex.getMessage());
            }
            CheckpointStore.open(dir, manifest()).close();   // the original still resumes
            // An equal limit in another spelling is the same limit.
            CheckpointStore.open(dir, with(m -> { m.put("maxEstimatedUsd", "1.0"); return m; })).close();
        } finally {
            delete(dir);
        }
    }

    @Test
    void manifestRejectsInconsistentOrMalformedIdentity() {
        assertThrows(IllegalArgumentException.class, () -> with(m -> { m.put("dirtyDiffSha256", null); return m; }));
        assertThrows(IllegalArgumentException.class, () -> with(m -> { m.put("appCommit", "abc"); return m; }));
        assertThrows(IllegalArgumentException.class, () -> with(m -> { m.put("plannedQuestionIds", List.of("q1", "q1")); return m; }));
        assertThrows(IllegalArgumentException.class, () -> with(m -> { m.put("repoFullName", "<YOUR-GITHUB-USERNAME>/x"); return m; }));
        assertThrows(IllegalArgumentException.class, () -> with(m -> { m.put("maxEstimatedUsd", "0"); return m; }));
        assertThrows(IllegalArgumentException.class, () -> with(m -> { m.put("pricingSha256", "short"); return m; }));
    }

    @Test
    void closeIsIdempotentAndSecondWriterIsRefused() throws Exception {
        Path dir = tempDir();
        try {
            CheckpointStore s = CheckpointStore.open(dir, manifest());
            assertThrows(RuntimeException.class, () -> CheckpointStore.open(dir, manifest()));
            s.close();
            s.close();
            assertThrows(IllegalStateException.class, s::beginSession);
            CheckpointStore.open(dir, manifest()).close();
        } finally {
            delete(dir);
        }
    }

    // ------------------------------------------------------------ planner

    private static Map<String, Object> ev(String type, String q, int attempt) {
        return Map.of("type", type, "questionId", q, "repetition", new BigDecimal(1),
                "mode", "BLOCKING", "attempt", new BigDecimal(attempt));
    }

    private static final Map<String, Object> RUN_STARTED = Map.of("type", "RUN_STARTED");

    @Test
    void planMarksDanglingAttemptAndRetriesWithNextAttempt() {
        Plan p = ResumePlanner.plan(List.of(RUN_STARTED,
                ev("STARTED", "q01", 1), ev("COMPLETED", "q01", 1),
                ev("STARTED", "q02", 1)), manifest());
        assertEquals(List.of(key("q02", 1)), p.markInterrupted());
        assertEquals(List.of(key("q02", 2), key("q03", 1)), p.toRun());
        assertEquals(1, p.completedUnits());
    }

    @Test
    void failedIsTerminalAndInterruptedHistoryIsKeptAfterASuccessfulRetry() {
        Plan p = ResumePlanner.plan(List.of(
                ev("STARTED", "q01", 1), ev("FAILED", "q01", 1),
                ev("STARTED", "q02", 1), ev("INTERRUPTED", "q02", 1),
                ev("STARTED", "q02", 2), ev("COMPLETED", "q02", 2)), manifest());
        assertEquals(List.of(), p.markInterrupted());
        assertEquals(List.of(key("q03", 1)), p.toRun());
        assertEquals(1, p.failedUnits());
        assertEquals(1, p.completedUnits());
        assertEquals(List.of(key("q02", 1)), p.interruptedHistory());
    }

    @Test
    void attemptBudgetExhaustsAndAttemptsBeyondItAreCorruption() {
        Plan p = ResumePlanner.plan(List.of(
                ev("STARTED", "q01", 1), ev("INTERRUPTED", "q01", 1),
                ev("STARTED", "q01", 2)), manifest().plannedUnits().subList(0, 1), 2);
        assertEquals(List.of(key("q01", 2)), p.markInterrupted());
        assertEquals(List.of(), p.toRun());
        assertEquals(List.of(manifest().plannedUnits().get(0)), p.exhausted());
        assertThrows(IllegalStateException.class, () -> ResumePlanner.plan(List.of(
                ev("STARTED", "q01", 1), ev("INTERRUPTED", "q01", 1),
                ev("STARTED", "q01", 2), ev("INTERRUPTED", "q01", 2),
                ev("STARTED", "q01", 3)), manifest().plannedUnits(), 2));
    }

    @Test
    void invalidHistoriesAreCorruption() {
        assertThrows(IllegalStateException.class, () -> ResumePlanner.plan(List.of(ev("COMPLETED", "q01", 1)), manifest()));
        assertThrows(IllegalStateException.class, () -> ResumePlanner.plan(List.of(
                ev("STARTED", "q01", 1), ev("COMPLETED", "q01", 1), ev("FAILED", "q01", 1)), manifest()));
        assertThrows(IllegalStateException.class, () -> ResumePlanner.plan(List.of(ev("STARTED", "q01", 2)), manifest()));
        assertThrows(IllegalStateException.class, () -> ResumePlanner.plan(List.of(
                ev("STARTED", "q01", 1), ev("STARTED", "q01", 2)), manifest()));
        assertThrows(IllegalStateException.class, () -> ResumePlanner.plan(List.of(
                ev("STARTED", "q01", 1), ev("COMPLETED", "q01", 1), ev("STARTED", "q01", 2)), manifest()));
        assertThrows(IllegalStateException.class, () -> ResumePlanner.plan(List.of(
                ev("STARTED", "q01", 1), ev("FAILED", "q01", 1), ev("STARTED", "q01", 2)), manifest()));
        assertThrows(IllegalStateException.class, () -> ResumePlanner.plan(List.of(ev("STARTED", "q99", 1)), manifest()));
    }
}
