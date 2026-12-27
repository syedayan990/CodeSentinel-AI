package in.CodeSentinel.CodeSentinel_AI.rag.api;

import java.util.List;
import java.util.Objects;

/**
 * Events produced by a streamed RAG answer ({@code POST /api/chat/stream}).
 *
 * <p>Wire names (set by the controller): {@link Meta} = {@code meta},
 * {@link Token} = {@code token}, {@link Done} = {@code done},
 * {@link Failure} = {@code error}. {@link Heartbeat} is written as an SSE
 * comment and carries no data.
 *
 * <p>Payloads never contain the question, retrieved code, provider error
 * messages or credentials.
 */
public sealed interface RagStreamEvent {

    /**
     * Sent first, once preparation succeeded. {@code requestId} is a random
     * correlation id (also written to the server log for this stream).
     */
    record Meta(
            String requestId,
            int excerptsSent,
            int vectorHits,
            int keywordHits,
            Double bestDistance
    ) implements RagStreamEvent {

        public Meta {
            Objects.requireNonNull(requestId, "requestId");
        }

        public static Meta of(String requestId, RetrievalStats stats) {
            return new Meta(
                    requestId,
                    stats.excerptsSent(),
                    stats.vectorHits(),
                    stats.keywordHits(),
                    stats.bestDistance()
            );
        }
    }

    /** A piece of the sanitized answer text. Concatenated tokens are a prefix of {@link Done#answer()}. */
    record Token(String t) implements RagStreamEvent {

        public Token {
            Objects.requireNonNull(t, "t");
        }
    }

    /**
     * Final event. {@code answer} is always the complete, sanitized final answer
     * (the not-found message when {@code found} is false); clients should treat it
     * as authoritative. {@code answeredBy} (Part 10) is the route that produced it,
     * as in {@link ChatAnswer#answeredBy()}; null when the event was built without it.
     */
    record Done(
            boolean found,
            boolean grounded,
            List<Citation> citations,
            UsageInfo usage,
            String model,
            long latencyMs,
            String answer,
            String answeredBy,
            Boolean truncated,
            List<String> suggestions
    ) implements RagStreamEvent {

        public Done {
            citations = citations == null ? List.of() : List.copyOf(citations);
            truncated = truncated != null && truncated;
            suggestions = suggestions == null ? List.of() : List.copyOf(suggestions);
        }

        /** Pre-Part-10 shape (no route). */
        public Done(boolean found, boolean grounded, List<Citation> citations, UsageInfo usage, String model,
                    long latencyMs, String answer) {
            this(found, grounded, citations, usage, model, latencyMs, answer, null);
        }

        /** Without {@code truncated} (answer-policy fix issue 7). */
        public Done(boolean found, boolean grounded, List<Citation> citations, UsageInfo usage, String model,
                    long latencyMs, String answer, String answeredBy) {
            this(found, grounded, citations, usage, model, latencyMs, answer, answeredBy, false);
        }

        /** Without suggestions (Phase H). */
        public Done(boolean found, boolean grounded, List<Citation> citations, UsageInfo usage, String model,
                    long latencyMs, String answer, String answeredBy, Boolean truncated) {
            this(found, grounded, citations, usage, model, latencyMs, answer, answeredBy, truncated, List.of());
        }

        public static Done of(ChatAnswer a) {
            return new Done(
                    a.found(),
                    a.grounded(),
                    a.citations(),
                    a.usage(),
                    a.model(),
                    a.latencyMs(),
                    a.answer(),
                    a.answeredBy(),
                    a.truncated(),
                    a.suggestions()
            );
        }
    }

    /**
     * Phase I: one preparation step, sent as the {@code status} event while the answer is prepared and while the
     * model thinks. {@code detail} holds counts only (never question, path or excerpt text); {@code elapsedMs} counts
     * from the start of the request. Older clients ignore the event.
     */
    record Status(String stage, Detail detail, long elapsedMs) implements RagStreamEvent {

        public static final String UNDERSTANDING = "understanding";
        public static final String REWRITING = "rewriting";
        public static final String SEARCHING = "searching";
        public static final String READING = "reading";
        public static final String THINKING = "thinking";
        public static final String WRITING = "writing";

        /** Counts of the {@code reading} step (null for the other steps). */
        public record Detail(Integer excerpts, Integer files) {
        }

        public Status {
            Objects.requireNonNull(stage, "stage");
        }
    }

    /** A safe error code and message; sent as the {@code error} event, then the stream ends. */
    record Failure(String code, String message) implements RagStreamEvent {

        public Failure {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(message, "message");
        }
    }

    /** Keep-alive while the answer is held back; written as an SSE comment. */
    record Heartbeat() implements RagStreamEvent {
    }
}
