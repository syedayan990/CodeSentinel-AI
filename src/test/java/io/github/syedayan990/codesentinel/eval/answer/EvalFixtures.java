package io.github.syedayan990.codesentinel.eval.answer;

import io.github.syedayan990.codesentinel.eval.answer.checkpoint.EvalKey;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.RunManifest;
import io.github.syedayan990.codesentinel.eval.answer.report.RunResult;
import io.github.syedayan990.codesentinel.rag.trace.UsageRecord;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Offline fixtures for the eval tests. Nothing here touches a network, database or Redis. */
final class EvalFixtures {

    static final String APP_COMMIT = "1111111111111111111111111111111111111111";
    static final String REPO_SHA = "3be767b4d6ebde5e331302c546d31a3e6884737c";
    static final String SHA_A = "a".repeat(64);
    static final String SHA_B = "b".repeat(64);
    static final String SHA_D = "d".repeat(64);

    private EvalFixtures() {
    }

    static Map<String, String> settings() {
        Map<String, String> s = new TreeMap<>();
        s.put("chat.timeout", "PT2M5S");
        s.put("chat.maxRetries", "1");
        s.put("embedding.timeout", "PT15S");
        s.put("embedding.maxRetries", "1");
        s.put("rag.maxContextChars", "24000");
        return s;
    }

    static RunManifest manifest(String datasetSha, String pricingId, String pricingSha, String mode,
                                List<String> ids, int reps, int maxAttempts) {
        return new RunManifest(RunManifest.SCHEMA_VERSION, "run-1", "v1", datasetSha, 50,
                "someone/spring-petclinic", REPO_SHA, APP_COMMIT, true, SHA_D,
                "chat-model", "embed-model", pricingId, pricingSha,
                100, "1.00", 2, 20_000, 1000, 2_000,
                mode, reps, maxAttempts, ids, settings());
    }

    static RunManifest manifest() {
        return manifest(SHA_A, "test-2026-01", SHA_B, "BLOCKING", List.of("q01", "q02", "q03"), 1, 3);
    }

    /** A completed blocking attempt with reported usage, both calls made. */
    static RunResult completed(EvalKey k, boolean found, List<String> cited, boolean mentionsAll) {
        return new RunResult(k.questionId(), k.repetition(), k.mode(), k.attempt(), "COMPLETED", null,
                found, found, found ? "GROUNDED" : null, true, "VECTOR",
                List.of("src/A.java", "src/B.java"), List.of("src/A.java"), cited,
                cited.stream().map(p -> p + ":1-2").toList(), mentionsAll,
                Map.of("EMBEDDING", 5L, "MODEL", 100L), 120L, null, null, null, null,
                UsageRecord.chat(1000, 100, 0, 0), UsageRecord.embedding(10),
                "chat-model-2026-01-01", "embed-model", 1, 1, 1500L, 30L, 1, 1, 0);
    }

    /** The gate answered without a chat call. */
    static RunResult notCalled(EvalKey k) {
        return new RunResult(k.questionId(), k.repetition(), k.mode(), k.attempt(), "NOT_CALLED", null,
                false, false, null, false, "NO_STRONG_EVIDENCE",
                List.of("src/A.java"), List.of(), List.of(), List.of(), false,
                Map.of("EMBEDDING", 5L), 20L, null, null, null, null,
                UsageRecord.notApplicable(), UsageRecord.embedding(10),
                null, "embed-model", 0, 1, null, 30L, null, 1, 0);
    }

    /** The chat call started and failed: one call, usage MISSING, attempts as given. */
    static RunResult failedChat(EvalKey k, Integer chatAttempts) {
        return new RunResult(k.questionId(), k.repetition(), k.mode(), k.attempt(), "FAILED", "LLM_UNAVAILABLE",
                null, null, null, true, "VECTOR",
                List.of("src/A.java"), List.of("src/A.java"), List.of(), List.of(), null,
                Map.of("EMBEDDING", 5L), 50L, null, null, null, null,
                UsageRecord.missing(), UsageRecord.embedding(10),
                null, "embed-model", 1, 1, 1500L, 30L, chatAttempts, 1, 0);
    }

    static Path tempDir() throws Exception {
        return Files.createTempDirectory("cs-eval-test");
    }

    static void delete(Path dir) throws Exception {
        try (var s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}
