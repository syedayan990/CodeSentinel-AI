package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.rag.RetrievalBenchmarkIT.Split;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fingerprint of everything a benchmark number depends on, and the HOLDOUT guard.
 * Pure functions so the invalidation rules are unit-tested offline (BenchmarkFingerprintTest).
 *
 * <p>Inputs: gate parameters and word lists, the source text of the gate / retrieval classes
 * AND of the benchmark's own evaluation code (evaluator, this class, the benchmark test with
 * its dataset and split assignments), the evaluator version, the dataset description, the
 * indexed commit SHA, the embedding model/dimensions and the app.rag.* values.
 */
final class BenchmarkFingerprint {

    private static final String MAIN = "src/main/java/in/CodeSentinel/CodeSentinel_AI/rag/";
    private static final String TEST = "src/test/java/in/CodeSentinel/CodeSentinel_AI/rag/";

    /** Every source file whose change must invalidate a frozen HOLDOUT. */
    static final List<String> SOURCES = List.of(
            MAIN + "NotFoundGate.java",
            MAIN + "QueryTerms.java",
            MAIN + "HybridRetriever.java",
            MAIN + "CandidateFusion.java",
            MAIN + "KeywordQueryBuilder.java",
            MAIN + "QuestionIdentifiers.java",
            MAIN + "RagService.java",
            MAIN + "RagProperties.java",
            // answer-policy fix: post-fusion selection, overview retrieval and the prompt
            MAIN + "ExcerptSelection.java",
            MAIN + "QuestionIntent.java",
            MAIN + "RepoMapBuilder.java",
            MAIN + "PromptBuilder.java",
            TEST + "BenchmarkEvaluator.java",
            TEST + "BenchmarkFingerprint.java",
            TEST + "RetrievalBenchmarkIT.java");

    private BenchmarkFingerprint() {
    }

    /** Source texts (line endings normalised), keyed by path; fails if any is missing. */
    static Map<String, String> readSources() throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        for (String path : SOURCES) {
            out.put(path, Files.readString(Path.of(path)).replace("\r\n", "\n"));
        }
        return out;
    }

    static String compute(Map<String, String> sources, String gateParameters, String evaluatorVersion,
                          String dataset, String indexedSha, String embedding, String ragConfig) {
        StringBuilder in = new StringBuilder();
        in.append("gate=").append(gateParameters).append('\n');
        in.append("evaluator=").append(evaluatorVersion).append('\n');
        sources.forEach((path, text) -> in.append("src:").append(path).append('=')
                .append(sha256(text)).append('\n'));
        in.append("dataset=").append(sha256(dataset)).append('\n');
        in.append("indexedSha=").append(indexedSha).append('\n');
        in.append("embedding=").append(embedding).append('\n');
        in.append("rag=").append(ragConfig).append('\n');
        // answer-policy fix issue 1: a benchmark number belongs to one answer policy
        in.append("prompt=").append(PromptBuilder.PROMPT_VERSION).append('\n');
        return sha256(in.toString());
    }

    /**
     * TUNE always runs. HOLDOUT runs only when the frozen fingerprint is given and equals the
     * current one.
     */
    static void requireFrozen(Split split, String frozen, String current) {
        if (split != Split.HOLDOUT) {
            return;
        }
        if (frozen == null || frozen.isBlank()) {
            throw new IllegalStateException(
                    "HOLDOUT needs -Dbenchmark.frozenFingerprint from the frozen TUNE run.");
        }
        if (!frozen.equals(current)) {
            throw new IllegalStateException("HOLDOUT refused: parameters, code, evaluator, dataset, commit"
                    + " or config changed since TUNE was frozen (frozen=" + frozen + ", current=" + current + ").");
        }
    }

    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
