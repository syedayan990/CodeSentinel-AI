package io.github.syedayan990.codesentinel.rag.trace;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.rag.trace.RecordingRagTrace.TraceSnapshot;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Endpoint;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Outcome;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Creates the per-request trace for real chat requests (development diagnostics).
 *
 * <ul>
 *   <li><b>Off unless explicitly enabled</b>: {@code app.rag.trace.enabled} (env {@code APP_RAG_TRACE_ENABLED}),
 *       default false. Disabled, {@link #start} returns the shared {@link RagTrace#NOOP} and allocates nothing.</li>
 *   <li><b>Never in production</b>: enabling it while a {@code prod} or {@code production} profile is active
 *       fails application startup.</li>
 *   <li><b>No client control</b>: only server configuration decides; no request parameter, header or endpoint
 *       exists, and traces are only written to the log, never to PostgreSQL or Redis.</li>
 *   <li><b>Request-scoped</b>: every {@link #start} creates a new {@link RecordingRagTrace} with its own id; nothing
 *       is shared between requests or users.</li>
 * </ul>
 */
@Component
public class RagTraceFactory {

    public static final String PROPERTY = "app.rag.trace.enabled";
    static final Set<String> PRODUCTION_PROFILES = Set.of("prod", "production");

    /** Tracing off (unit tests, the eval context and every constructor that does not pass a factory). */
    public static final RagTraceFactory DISABLED = new RagTraceFactory(false, RagTraceLog::emit);

    private final boolean enabled;
    private final Consumer<TraceSnapshot> sink;

    @Autowired
    public RagTraceFactory(@Value("${" + PROPERTY + ":false}") boolean enabled, Environment environment) {
        this(enabled, RagTraceLog::emit);
        if (enabled) {
            String[] active = environment == null ? new String[0] : environment.getActiveProfiles();
            boolean production = Arrays.stream(active)
                    .map(p -> p.toLowerCase(Locale.ROOT))
                    .anyMatch(PRODUCTION_PROFILES::contains);
            if (production) {
                throw new IllegalStateException(PROPERTY + "=true is not allowed while a production profile ("
                        + String.join(", ", PRODUCTION_PROFILES) + ") is active. RAG tracing is a development tool.");
            }
        }
    }

    /** For tests: an explicit sink instead of the log. */
    RagTraceFactory(boolean enabled, Consumer<TraceSnapshot> sink) {
        this.enabled = enabled;
        this.sink = sink;
    }

    /** Test seam (same package and RAG tests): a factory that hands each completed snapshot to {@code sink}. */
    public static RagTraceFactory recordingTo(Consumer<TraceSnapshot> sink) {
        return new RagTraceFactory(true, sink);
    }

    public boolean enabled() {
        return enabled;
    }

    /** NOOP when disabled; otherwise a fresh trace that emits once, when the request is completely over. */
    public RagTrace start(Endpoint endpoint) {
        if (!enabled) {
            return RagTrace.NOOP;
        }
        return new RecordingRagTrace(System::nanoTime, null, UUID.randomUUID().toString(), endpoint, sink);
    }

    /**
     * Records an exception that escaped the RAG service on a traced request. Only a fixed code is kept: the API
     * error code for {@link ApiException}, otherwise {@code INTERNAL_ERROR}; never the message. A code or outcome
     * the service already recorded wins (first write wins in {@link RecordingRagTrace}).
     */
    public static void recordEscaped(RagTrace trace, RuntimeException e) {
        if (!trace.enabled()) {
            return;
        }
        trace.failure(e instanceof ApiException api && api.getCode() != null ? api.getCode() : "INTERNAL_ERROR");
        trace.outcome(Thread.currentThread().isInterrupted() ? Outcome.INTERRUPTED : Outcome.FAILED);
    }
}
