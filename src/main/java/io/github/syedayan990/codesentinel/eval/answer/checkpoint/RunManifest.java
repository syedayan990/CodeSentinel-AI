package io.github.syedayan990.codesentinel.eval.answer.checkpoint;

import io.github.syedayan990.codesentinel.eval.answer.json.MiniJson;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Identity of a run. Every field is pinned: a resumed run must match all of them, otherwise
 * it is a different experiment and needs a new runId.
 *
 * <p>Pinned: app commit, dirty flag and dirty-diff fingerprint; dataset SHA-256 and size;
 * the ACTUAL indexed repository full name and commit SHA; model ids; pricing snapshot id AND
 * content SHA-256 (an edited file with the same id is rejected); budget limits (logical calls,
 * USD, HTTP attempts per logical call); prompt/token bounds; mode, repetitions, attempt budget,
 * planned question ids; and every other setting that affects cost or reproducibility in
 * {@link #settings} (timeouts, retries, RAG and stream settings, source fingerprint, ...).
 */
public record RunManifest(
        int schemaVersion,
        String runId,
        String datasetVersion,
        String datasetSha256,
        int datasetQuestionCount,
        String repoFullName,
        String repoSha,
        String appCommit,
        boolean dirtyWorkingTree,
        String dirtyDiffSha256,
        String chatModel,
        String embeddingModel,
        String pricingSnapshotId,
        String pricingSha256,
        int maxLogicalCalls,
        String maxEstimatedUsd,
        int maxHttpAttemptsPerLogicalCall,
        long maxChatInputTokens,
        int maxChatOutputTokens,
        long maxEmbeddingInputTokens,
        String mode,
        int repetitions,
        int maxAttemptsPerUnit,
        List<String> plannedQuestionIds,
        Map<String, String> settings
) {
    public static final int SCHEMA_VERSION = 3;

    public RunManifest {
        Objects.requireNonNull(runId, "runId");
        requireSha(datasetSha256, "datasetSha256");
        requireSha(pricingSha256, "pricingSha256");
        Objects.requireNonNull(repoFullName, "repoFullName");
        Objects.requireNonNull(pricingSnapshotId, "pricingSnapshotId");
        Objects.requireNonNull(appCommit, "appCommit");
        Objects.requireNonNull(chatModel, "chatModel");
        Objects.requireNonNull(embeddingModel, "embeddingModel");
        if (schemaVersion != SCHEMA_VERSION) {
            throw new IllegalArgumentException("unsupported manifest schemaVersion " + schemaVersion);
        }
        if (!runId.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new IllegalArgumentException("runId may contain only letters, digits, . _ - (max 64)");
        }
        if (!repoFullName.matches("[A-Za-z0-9-]+/[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("repoFullName must look like owner/name");
        }
        if (repoSha == null || !repoSha.matches("[0-9a-f]{40}")) {
            throw new IllegalArgumentException("repoSha must be a full 40-character SHA");
        }
        if (!"BLOCKING".equals(mode) && !"STREAM".equals(mode)) {
            throw new IllegalArgumentException("mode must be BLOCKING or STREAM");
        }
        if (repetitions < 1 || maxAttemptsPerUnit < 1 || datasetQuestionCount < 1) {
            throw new IllegalArgumentException("repetitions, maxAttemptsPerUnit and datasetQuestionCount must be >= 1");
        }
        if (maxLogicalCalls < 1 || maxHttpAttemptsPerLogicalCall < 1 || maxChatInputTokens < 1
                || maxChatOutputTokens < 1 || maxEmbeddingInputTokens < 1) {
            throw new IllegalArgumentException("budget limits and token bounds must be >= 1");
        }
        maxEstimatedUsd = normalizeUsd(maxEstimatedUsd);
        if (plannedQuestionIds == null || plannedQuestionIds.isEmpty()) {
            throw new IllegalArgumentException("plannedQuestionIds is required");
        }
        plannedQuestionIds = List.copyOf(plannedQuestionIds);
        if (plannedQuestionIds.stream().distinct().count() != plannedQuestionIds.size()) {
            throw new IllegalArgumentException("plannedQuestionIds contains duplicates");
        }
        if (!appCommit.matches("[0-9a-f]{40}")) {
            throw new IllegalArgumentException("appCommit must be a full 40-character git SHA");
        }
        if (dirtyWorkingTree == (dirtyDiffSha256 == null)) {
            throw new IllegalArgumentException("dirtyDiffSha256 is required exactly when the working tree is dirty");
        }
        settings = settings == null ? Map.of() : Map.copyOf(new TreeMap<>(settings));
    }

    /** Canonical USD string ("1.50" and "1.5" are the same limit); must be > 0. */
    public static String normalizeUsd(String usd) {
        if (usd == null) {
            throw new IllegalArgumentException("maxEstimatedUsd is required");
        }
        BigDecimal v = new BigDecimal(usd.trim());
        if (v.signum() <= 0) {
            throw new IllegalArgumentException("maxEstimatedUsd must be > 0");
        }
        return v.stripTrailingZeros().toPlainString();
    }

    private static void requireSha(String v, String name) {
        if (v == null || !v.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(name + " must be a SHA-256 hex string");
        }
    }

    /** Planned units in deterministic order: repetition, then planned question order. */
    public List<EvalKey.Unit> plannedUnits() {
        List<EvalKey.Unit> units = new ArrayList<>();
        for (int rep = 1; rep <= repetitions; rep++) {
            for (String q : plannedQuestionIds) {
                units.add(new EvalKey.Unit(q, rep, mode));
            }
        }
        return units;
    }

    /** Names of fields that differ (settings as "settings.key"); empty means the run may resume. */
    public List<String> mismatchesForResume(RunManifest other) {
        List<String> diff = new ArrayList<>();
        Map<String, Object> a = toMap();
        Map<String, Object> b = other.toMap();
        for (String k : a.keySet()) {
            if ("settings".equals(k)) {
                continue;
            }
            if (!Objects.equals(a.get(k), b.get(k))) {
                diff.add(k);
            }
        }
        TreeMap<String, String> keys = new TreeMap<>(settings);
        other.settings.forEach(keys::putIfAbsent);
        for (String k : keys.keySet()) {
            if (!Objects.equals(settings.get(k), other.settings.get(k))) {
                diff.add("settings." + k);
            }
        }
        return diff;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schemaVersion", schemaVersion);
        m.put("runId", runId);
        m.put("datasetVersion", datasetVersion);
        m.put("datasetSha256", datasetSha256);
        m.put("datasetQuestionCount", datasetQuestionCount);
        m.put("repoFullName", repoFullName);
        m.put("repoSha", repoSha);
        m.put("appCommit", appCommit);
        m.put("dirtyWorkingTree", dirtyWorkingTree);
        m.put("dirtyDiffSha256", dirtyDiffSha256);
        m.put("chatModel", chatModel);
        m.put("embeddingModel", embeddingModel);
        m.put("pricingSnapshotId", pricingSnapshotId);
        m.put("pricingSha256", pricingSha256);
        m.put("maxLogicalCalls", maxLogicalCalls);
        m.put("maxEstimatedUsd", maxEstimatedUsd);
        m.put("maxHttpAttemptsPerLogicalCall", maxHttpAttemptsPerLogicalCall);
        m.put("maxChatInputTokens", maxChatInputTokens);
        m.put("maxChatOutputTokens", maxChatOutputTokens);
        m.put("maxEmbeddingInputTokens", maxEmbeddingInputTokens);
        m.put("mode", mode);
        m.put("repetitions", repetitions);
        m.put("maxAttemptsPerUnit", maxAttemptsPerUnit);
        m.put("plannedQuestionIds", plannedQuestionIds);
        m.put("settings", new TreeMap<>(settings));
        return m;
    }

    public static RunManifest fromMap(Map<String, Object> m) {
        Map<String, String> settings = new TreeMap<>();
        Map<String, Object> raw = MiniJson.obj(m, "settings");
        if (raw != null) {
            for (String k : raw.keySet()) {
                settings.put(k, MiniJson.str(raw, k));
            }
        }
        return new RunManifest(
                MiniJson.integer(m, "schemaVersion"),
                MiniJson.requireStr(m, "runId"),
                MiniJson.str(m, "datasetVersion"),
                MiniJson.requireStr(m, "datasetSha256"),
                MiniJson.integer(m, "datasetQuestionCount"),
                MiniJson.requireStr(m, "repoFullName"),
                MiniJson.requireStr(m, "repoSha"),
                MiniJson.requireStr(m, "appCommit"),
                Boolean.TRUE.equals(MiniJson.bool(m, "dirtyWorkingTree")),
                MiniJson.str(m, "dirtyDiffSha256"),
                MiniJson.requireStr(m, "chatModel"),
                MiniJson.requireStr(m, "embeddingModel"),
                MiniJson.requireStr(m, "pricingSnapshotId"),
                MiniJson.requireStr(m, "pricingSha256"),
                MiniJson.integer(m, "maxLogicalCalls"),
                MiniJson.requireStr(m, "maxEstimatedUsd"),
                MiniJson.integer(m, "maxHttpAttemptsPerLogicalCall"),
                MiniJson.longValue(m, "maxChatInputTokens"),
                MiniJson.integer(m, "maxChatOutputTokens"),
                MiniJson.longValue(m, "maxEmbeddingInputTokens"),
                MiniJson.requireStr(m, "mode"),
                MiniJson.integer(m, "repetitions"),
                MiniJson.integer(m, "maxAttemptsPerUnit"),
                MiniJson.strList(m, "plannedQuestionIds"),
                settings);
    }
}
