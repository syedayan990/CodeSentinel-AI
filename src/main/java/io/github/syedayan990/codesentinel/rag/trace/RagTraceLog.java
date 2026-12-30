package io.github.syedayan990.codesentinel.rag.trace;

import io.github.syedayan990.codesentinel.eval.answer.json.MiniJson;
import io.github.syedayan990.codesentinel.rag.trace.RecordingRagTrace.TraceSnapshot;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Stage;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.StreamMark;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns one finished development trace into ONE compact JSON log line on the logger {@value #LOGGER}.
 *
 * <p>The snapshot it formats can only hold what {@link RagTrace} accepts: paths, symbol names, line ranges,
 * numeric scores, counts, timings, model ids, usage and fixed codes. There is no field for the question,
 * prompt, code, answer, vectors, chunk ids or exception messages, so none can be logged.
 *
 * <p>Each channel's score keeps its own name and meaning: {@code distance} (vector, cosine distance),
 * {@code tsRankCd} (keyword), {@code matchRank} (identifier, 1/2/3) and {@code rrf} (fused).
 */
public final class RagTraceLog {

    public static final String LOGGER = "codesentinel.rag.trace";
    public static final String EVENT = "rag_trace";

    private static final Logger log = LoggerFactory.getLogger(LOGGER);

    private RagTraceLog() {
    }

    /** Writes the event at INFO. Never throws (a formatting problem is logged as a fixed warning instead). */
    public static void emit(TraceSnapshot s) {
        try {
            log.info("{}", format(s));
        } catch (RuntimeException e) {
            log.warn("{\"event\":\"{}\",\"traceId\":\"{}\",\"error\":\"TRACE_FORMAT_FAILED\"}", EVENT,
                    s == null ? null : s.traceId());
        }
    }

    /** The JSON line for a snapshot (package-visible for tests). */
    static String format(TraceSnapshot s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("event", EVENT);
        m.put("traceId", s.traceId());
        m.put("endpoint", s.endpoint());
        m.put("outcome", s.outcome());
        m.put("failureCode", s.failureCode());
        m.put("gateReason", s.gateReason());
        m.put("grounding", s.grounding());
        m.put("repoId", s.repoId());
        m.put("indexedCommit", s.indexedCommit());

        RecordingRagTrace.RetrievalLimits limits = s.retrievalLimits();
        if (limits != null) {
            Map<String, Object> l = new LinkedHashMap<>();
            l.put("vectorTopK", limits.vectorTopK());
            l.put("keywordTopK", limits.keywordTopK());
            l.put("finalTopK", limits.finalTopK());
            l.put("maxDistance", finite(limits.maxDistance()));
            m.put("limits", l);
        }
        RecordingRagTrace.RetrievalCounts counts = s.retrievalCounts();
        if (counts != null) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("vector", counts.vectorHits());
            c.put("keyword", counts.keywordHits());
            c.put("identifier", counts.identifierHits());
            c.put("bestVectorDistance", finite(counts.bestDistance()));
            m.put("counts", c);
        }

        Map<String, Object> candidates = new LinkedHashMap<>();
        candidates.put("vector", refs(s.vectorCandidates(), "distance"));
        candidates.put("keyword", refs(s.keywordCandidates(), "tsRankCd"));
        candidates.put("identifier", refs(s.identifierCandidates(), "matchRank"));
        candidates.put("fused", refs(s.rankedCandidates(), "rrf"));
        m.put("candidates", candidates);
        m.put("sent", refs(s.sentExcerpts(), null));

        Map<String, Object> timings = new LinkedHashMap<>();
        for (Stage stage : Stage.values()) {
            Long ms = s.stageMs().get(stage);
            if (ms != null) {
                timings.put(stage.name(), ms);
            }
        }
        timings.put("TOTAL", s.totalMs());
        m.put("timingsMs", timings);
        if (!s.streamMarkMs().isEmpty()) {
            Map<String, Object> marks = new LinkedHashMap<>();
            for (StreamMark mark : StreamMark.values()) {
                Long ms = s.streamMarkMs().get(mark);
                if (ms != null) {
                    marks.put(mark.name(), ms);
                }
            }
            m.put("streamMarksMs", marks);
        }

        Map<String, Object> models = new LinkedHashMap<>();
        models.put("embedding", s.embeddingModel());
        models.put("chat", s.responseModel());
        m.put("models", models);

        Map<String, Object> calls = new LinkedHashMap<>();
        calls.put("embedding", s.embeddingLogicalCalls());
        calls.put("chat", s.chatLogicalCalls());
        m.put("calls", calls);

        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("embedding", usage(s.embeddingUsage()));
        usage.put("chat", usage(s.chatUsage()));
        m.put("usage", usage);
        m.put("accountingAnomalies", s.accountingAnomalies());
        return MiniJson.write(m);
    }

    private static List<Map<String, Object>> refs(List<CandidateRef> list, String scoreName) {
        List<Map<String, Object>> out = new ArrayList<>(list == null ? 0 : list.size());
        if (list == null) {
            return out;
        }
        for (CandidateRef c : list) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("rank", c.rank());
            r.put("path", c.path());
            r.put("symbol", c.symbol());
            r.put("startLine", c.startLine());
            r.put("endLine", c.endLine());
            if (scoreName != null) {
                Double score = finite(c.score());
                // match ranks are small integers by definition; print them as such
                r.put(scoreName, "matchRank".equals(scoreName) && score != null ? (Object) score.intValue() : score);
            }
            out.add(r);
        }
        return out;
    }

    private static Map<String, Object> usage(UsageRecord u) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (u == null) {
            return m;
        }
        m.put("status", u.status());
        m.put("inputTokens", u.inputTokens());
        m.put("outputTokens", u.outputTokens());
        m.put("cachedInputTokens", u.cachedInputTokens());
        m.put("reasoningTokens", u.reasoningTokens());
        return m;
    }

    private static Double finite(Double d) {
        return d == null || d.isNaN() || d.isInfinite() ? null : d;
    }
}
