package in.CodeSentinel.CodeSentinel_AI.rag.trace;

/** Holder for small trace enums so the package stays compact. */
public final class TraceTypes {

    private TraceTypes() {
    }

    /** Timed pipeline stages. Total time is measured by the trace itself from creation to {@code finish}. */
    public enum Stage { PERMISSION, EMBEDDING, RETRIEVAL, GATE, PROMPT_BUILD, MODEL }

    /** Stream milestones; each is recorded once, the first time it happens. */
    public enum StreamMark {
        /** First element of any kind from the provider stream, before the text gate. */
        PROVIDER_FIRST_CHUNK,
        /** First provider element that carries non-empty text, before the text gate. */
        PROVIDER_FIRST_TEXT,
        /** First post-gate token handed to the sink (in-process delivery; not browser/network receipt). */
        SINK_FIRST_TOKEN,
        /** Terminal event handed to the sink. */
        STREAM_DONE
    }

    /** How the traced request ended. */
    public enum Outcome { COMPLETED, NOT_CALLED, FAILED, TIMEOUT, CANCELLED, INTERRUPTED }

    /** Kind of paid provider invocation. */
    public enum CallKind { EMBEDDING, CHAT }
}
