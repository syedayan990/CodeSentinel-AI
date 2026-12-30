package io.github.syedayan990.codesentinel.eval.answer.report;

import io.github.syedayan990.codesentinel.eval.answer.json.MiniJson;
import io.github.syedayan990.codesentinel.rag.trace.UsageRecord;
import io.github.syedayan990.codesentinel.rag.trace.UsageStatus;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Result of one evaluation attempt, as stored in the checkpoint. It has no field for
 * question, prompt, excerpt or answer text and no database ids: the harness
 * computes {@code mentionsAll} from the answer and then drops the text.
 *
 * <p>Everything the budget needs to recompute this attempt's conservative charge on resume
 * is stored here: logical calls, per-call input-token bounds, HTTP attempts (null = UNKNOWN),
 * usage records and the reported model ids.
 */
public record RunResult(
        String questionId,
        int repetition,
        String mode,
        int attempt,
        String outcome,
        String failureCode,
        Boolean found,
        Boolean grounded,
        String grounding,
        Boolean llmCalled,
        String gateReason,
        List<String> rankedPaths,
        List<String> sentPaths,
        List<String> citedPaths,
        List<String> citationRefs,
        Boolean mentionsAll,
        Map<String, Long> stageMs,
        Long totalMs,
        Long providerFirstChunkMs,
        Long providerFirstTextMs,
        Long sinkFirstTokenMs,
        Long streamDoneMs,
        UsageRecord chatUsage,
        UsageRecord embeddingUsage,
        String responseModel,
        String embeddingModel,
        int chatLogicalCalls,
        int embeddingLogicalCalls,
        Long chatInputTokenBound,
        Long embeddingInputTokenBound,
        Integer chatHttpAttempts,
        Integer embeddingHttpAttempts,
        int accountingAnomalies
) {
    /** Outcomes that are an evaluated answer (the gate answering without the model is one). */
    public static final Set<String> EVALUATED = Set.of("COMPLETED", "NOT_CALLED");

    public RunResult {
        rankedPaths = rankedPaths == null ? List.of() : List.copyOf(rankedPaths);
        sentPaths = sentPaths == null ? List.of() : List.copyOf(sentPaths);
        citedPaths = citedPaths == null ? List.of() : List.copyOf(citedPaths);
        citationRefs = citationRefs == null ? List.of() : List.copyOf(citationRefs);
        stageMs = stageMs == null ? Map.of() : Map.copyOf(stageMs);
        if (outcome == null || outcome.isBlank()) {
            throw new IllegalArgumentException("outcome is required");
        }
        if (chatLogicalCalls < 0 || embeddingLogicalCalls < 0) {
            throw new IllegalArgumentException("logical calls must be >= 0");
        }
        if (chatLogicalCalls == 0 && chatUsage != null && chatUsage.status() != UsageStatus.NOT_APPLICABLE) {
            throw new IllegalArgumentException("chat usage without a chat call");
        }
        if (embeddingLogicalCalls == 0 && embeddingUsage != null
                && embeddingUsage.status() != UsageStatus.NOT_APPLICABLE) {
            throw new IllegalArgumentException("embedding usage without an embedding call");
        }
    }

    /** True when this attempt produced an evaluated answer. */
    public boolean evaluated() {
        return EVALUATED.contains(outcome);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("questionId", questionId);
        m.put("repetition", repetition);
        m.put("mode", mode);
        m.put("attempt", attempt);
        m.put("outcome", outcome);
        m.put("failureCode", failureCode);
        m.put("found", found);
        m.put("grounded", grounded);
        m.put("grounding", grounding);
        m.put("llmCalled", llmCalled);
        m.put("gateReason", gateReason);
        m.put("rankedPaths", rankedPaths);
        m.put("sentPaths", sentPaths);
        m.put("citedPaths", citedPaths);
        m.put("citationRefs", citationRefs);
        m.put("mentionsAll", mentionsAll);
        m.put("stageMs", new java.util.TreeMap<>(stageMs));
        m.put("totalMs", totalMs);
        m.put("providerFirstChunkMs", providerFirstChunkMs);
        m.put("providerFirstTextMs", providerFirstTextMs);
        m.put("sinkFirstTokenMs", sinkFirstTokenMs);
        m.put("streamDoneMs", streamDoneMs);
        m.put("chatUsage", usageToMap(chatUsage));
        m.put("embeddingUsage", usageToMap(embeddingUsage));
        m.put("responseModel", responseModel);
        m.put("embeddingModel", embeddingModel);
        m.put("chatLogicalCalls", chatLogicalCalls);
        m.put("embeddingLogicalCalls", embeddingLogicalCalls);
        m.put("chatInputTokenBound", chatInputTokenBound);
        m.put("embeddingInputTokenBound", embeddingInputTokenBound);
        m.put("chatHttpAttempts", chatHttpAttempts);
        m.put("embeddingHttpAttempts", embeddingHttpAttempts);
        m.put("accountingAnomalies", accountingAnomalies);
        return m;
    }

    public static RunResult fromMap(Map<String, Object> m) {
        Map<String, Long> stages = new LinkedHashMap<>();
        Map<String, Object> rawStages = MiniJson.obj(m, "stageMs");
        if (rawStages != null) {
            for (String k : rawStages.keySet()) {
                stages.put(k, MiniJson.longValue(rawStages, k));
            }
        }
        return new RunResult(
                MiniJson.requireStr(m, "questionId"),
                MiniJson.integer(m, "repetition"),
                MiniJson.requireStr(m, "mode"),
                MiniJson.integer(m, "attempt"),
                MiniJson.requireStr(m, "outcome"),
                MiniJson.str(m, "failureCode"),
                MiniJson.bool(m, "found"),
                MiniJson.bool(m, "grounded"),
                MiniJson.str(m, "grounding"),
                MiniJson.bool(m, "llmCalled"),
                MiniJson.str(m, "gateReason"),
                MiniJson.strList(m, "rankedPaths"),
                MiniJson.strList(m, "sentPaths"),
                MiniJson.strList(m, "citedPaths"),
                MiniJson.strList(m, "citationRefs"),
                MiniJson.bool(m, "mentionsAll"),
                stages,
                MiniJson.longValue(m, "totalMs"),
                MiniJson.longValue(m, "providerFirstChunkMs"),
                MiniJson.longValue(m, "providerFirstTextMs"),
                MiniJson.longValue(m, "sinkFirstTokenMs"),
                MiniJson.longValue(m, "streamDoneMs"),
                usageFromMap(MiniJson.obj(m, "chatUsage")),
                usageFromMap(MiniJson.obj(m, "embeddingUsage")),
                MiniJson.str(m, "responseModel"),
                MiniJson.str(m, "embeddingModel"),
                MiniJson.integer(m, "chatLogicalCalls"),
                MiniJson.integer(m, "embeddingLogicalCalls"),
                MiniJson.longValue(m, "chatInputTokenBound"),
                MiniJson.longValue(m, "embeddingInputTokenBound"),
                MiniJson.integer(m, "chatHttpAttempts"),
                MiniJson.integer(m, "embeddingHttpAttempts"),
                MiniJson.integer(m, "accountingAnomalies"));
    }

    public static Map<String, Object> usageToMap(UsageRecord u) {
        if (u == null) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", u.status());
        m.put("inputTokens", u.inputTokens());
        m.put("outputTokens", u.outputTokens());
        m.put("cachedInputTokens", u.cachedInputTokens());
        m.put("reasoningTokens", u.reasoningTokens());
        return m;
    }

    public static UsageRecord usageFromMap(Map<String, Object> m) {
        if (m == null) {
            return null;
        }
        return new UsageRecord(
                MiniJson.integer(m, "inputTokens"),
                MiniJson.integer(m, "outputTokens"),
                MiniJson.integer(m, "cachedInputTokens"),
                MiniJson.integer(m, "reasoningTokens"),
                UsageStatus.valueOf(MiniJson.requireStr(m, "status")));
    }
}
