package in.CodeSentinel.CodeSentinel_AI.rag.trace;

import in.CodeSentinel.CodeSentinel_AI.rag.trace.TraceTypes.CallKind;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.TraceTypes.Outcome;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.TraceTypes.Stage;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.TraceTypes.StreamMark;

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
