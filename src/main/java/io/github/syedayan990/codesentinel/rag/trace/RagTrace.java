package io.github.syedayan990.codesentinel.rag.trace;

import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.CallKind;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Outcome;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Stage;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.StreamMark;

import java.util.List;

/**
 * Evaluation instrumentation for one RAG request. Production code passes {@link #NOOP}.
 *
 * <p>Implementations never receive question, prompt, excerpt or answer text, credentials or
 * database ids; only sizes, timings, paths, fixed codes and provider usage.
 *
 * <p>Callers check {@link #enabled()} before doing any work only a recording trace needs
 * (clock reads, list building, usage mapping), so the production NOOP path costs one
 * interface call per hook and nothing else.
 *
 * <p>Logical provider calls are counted per <em>invocation</em>: {@link #providerCallStarting}
 * is called exactly once immediately before each paid provider invocation. Usage callbacks
 * never count calls, however many usage updates one invocation produces.
 */
public interface RagTrace {

    /** Stateless, immutable, thread-safe no-op used by every production code path. */
    RagTrace NOOP = NoopRagTrace.INSTANCE;

    /** False for NOOP: lets callers skip clock reads and list building in production. */
    boolean enabled();

    void stage(Stage stage, long nanos);

    /** Fused, ranked retrieval candidates (paths and line ranges only). */
    void rankedCandidates(List<CandidateRef> ranked);

    /** Excerpts actually included in the prompt sent to the model (paths and line ranges only). */
    void sentExcerpts(List<CandidateRef> sent);

    /**
     * Called once, immediately before a paid provider invocation, with a reliable upper bound
     * on its input tokens. A recording trace may veto the call by throwing (budget guard); the
     * exception must propagate before anything is sent, and the call then does not count.
     */
    void providerCallStarting(CallKind kind, long inputTokenUpperBound);

    /** Usage of the current embedding invocation. May be called more than once; never counts calls. */
    void embeddingUsage(UsageRecord usage);

    /** Usage of the current chat invocation. May be called more than once; never counts calls. */
    void chatUsage(UsageRecord usage);

    /** Model id reported by the chat response. */
    void responseModel(String model);

    /** Model id reported by the embedding response. */
    void embeddingModel(String model);

    /** Safe, fixed reason code of the not-found gate (for example VECTOR or NO_CHUNKS). */
    void gateReason(String reasonCode);

    /** Grounding verifier outcome name (for example GROUNDED), or null when not verified. */
    void grounding(String outcomeName);

    /** Safe failure code only (for example LLM_UNAVAILABLE); never an exception message. */
    void failure(String safeCode);

    void streamMark(StreamMark mark);

    void outcome(Outcome outcome);

    /** Marks the end of the request; total time is measured from trace creation. */
    void finish();

    // ---- development tracing of real requests. Defaults are no-ops, so NOOP and the
    // ---- evaluation harness are unchanged; only a recording trace stores anything.

    /** Correlation id of this traced request; null when nothing is recorded (NOOP). */
    default String traceId() {
        return null;
    }

    /** Repository being queried and the commit its index was built from. */
    default void repository(Long repoId, String indexedCommit) {
    }

    /**
     * Candidates of one retrieval channel BEFORE fusion, in that channel's own order (1-based rank).
     * {@link CandidateRef#score()} keeps the channel's meaning (see {@link TraceTypes.Channel}).
     */
    default void channelCandidates(TraceTypes.Channel channel, List<CandidateRef> candidates) {
    }

    /** Candidate counts per channel and the best (lowest) vector distance, or null when unknown. */
    default void retrievalCounts(int vectorHits, int keywordHits, int identifierHits, Double bestDistance) {
    }

    /** Retrieval limits in force for this request. */
    default void retrievalLimits(int vectorTopK, int keywordTopK, int finalTopK, double maxDistance) {
    }

    /**
     * The request is completely over (sync answer returned or thrown, stream closed). Implies {@link #finish()}.
     * A recording trace emits its single diagnostic event here, at most once however often this is called.
     */
    default void complete() {
        finish();
    }

    enum NoopRagTrace implements RagTrace {
        INSTANCE;

        @Override public boolean enabled() { return false; }
        @Override public void stage(Stage stage, long nanos) { }
        @Override public void rankedCandidates(List<CandidateRef> ranked) { }
        @Override public void sentExcerpts(List<CandidateRef> sent) { }
        @Override public void providerCallStarting(CallKind kind, long inputTokenUpperBound) { }
        @Override public void embeddingUsage(UsageRecord usage) { }
        @Override public void chatUsage(UsageRecord usage) { }
        @Override public void responseModel(String model) { }
        @Override public void embeddingModel(String model) { }
        @Override public void gateReason(String reasonCode) { }
        @Override public void grounding(String outcomeName) { }
        @Override public void failure(String safeCode) { }
        @Override public void streamMark(StreamMark mark) { }
        @Override public void outcome(Outcome outcome) { }
        @Override public void finish() { }
    }
}
