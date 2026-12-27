package in.CodeSentinel.CodeSentinel_AI.rag;

/**
 * Phase I: the steps of preparing an answer, as they happen (the stream turns them into {@code status} events).
 * Counts only: no question, path, excerpt or answer text ever passes through here.
 */
public interface RagProgress {

    /** The query rewriter is about to run (only when it applies). */
    default void rewriting() {
    }

    /** Embedding and retrieval start. */
    default void searching() {
    }

    /** The prompt is built from this many excerpts of this many distinct files. */
    default void reading(int excerpts, int files) {
    }

    RagProgress NONE = new RagProgress() {
    };
}
