package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.rag.trace.CandidateRef;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.TraceTypes.Channel;

import java.util.List;

/**
 * Read-only view of the per-channel retrieval candidates BEFORE fusion (Milestone 1 diagnostics).
 *
 * <p>{@link HybridRetriever} wraps the hit lists it already holds; nothing is copied or mapped unless a recording
 * trace asks, so the normal (untraced) path only pays for one small view object. Each channel keeps its own score
 * meaning (see {@link Channel}); references carry paths, symbols and line ranges only, never content or ids.
 */
@FunctionalInterface
public interface RetrievalChannels {

    /** No channel data (results built by tests, the benchmark's single-signal paths, or older callers). */
    RetrievalChannels NONE = (channel, limit) -> List.of();

    /** At most {@code limit} candidates of {@code channel}, in that channel's order, ranks starting at 1. */
    List<CandidateRef> candidates(Channel channel, int limit);
}
