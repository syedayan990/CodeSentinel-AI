package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.observability.CodeSentinelMetrics;
import in.CodeSentinel.CodeSentinel_AI.rag.api.ChatAnswer;
import in.CodeSentinel.CodeSentinel_AI.rag.api.RagStreamEvent;
import in.CodeSentinel.CodeSentinel_AI.budget.BudgetUnavailableException;
import in.CodeSentinel.CodeSentinel_AI.budget.DailyBudgetExceededException;
import in.CodeSentinel.CodeSentinel_AI.rag.api.UsageInfo;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.RagTrace;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.SpringAiUsage;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.TraceTypes.Outcome;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.TraceTypes.StreamMark;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs the generation part of {@code POST /api/chat/stream} for a request that
 * {@link RagService#prepare} has already accepted.
 *
 * <p>Event order: {@code meta}, zero or more {@code token}, then exactly one
 * terminal event ({@code done} or {@code error}); heartbeats (SSE comments) may be
 * interleaved. Token text passes through {@link StreamingTextGate}, so the
 * concatenated tokens are always a prefix of {@code done.answer}, which is the
 * result of the shared {@link RagService#finalizeAnswer} on the full raw output.
 *
 * <p>Signals (provider chunks, heartbeats, idle timeout, deadline) are merged into
 * one serialized Reactor pipeline. Client disconnect, shutdown and terminal events
 * dispose that pipeline, which cancels the provider subscription and all timers.
 *
 * <p><b>Writing.</b> The pipeline never writes to the HTTP response. It appends
 * events to a per-stream bounded buffer, and a shared bounded writer pool performs
 * the (blocking) servlet writes, at most one drain per stream at a time, so order
 * is preserved and provider callback threads are never blocked by a slow client.
 * If a client falls more than {@code streamBufferEvents} behind, the undelivered
 * events are discarded, the provider is cancelled and the stream ends with a
 * {@code CLIENT_TOO_SLOW} error (never a {@code done}). If no writer can be
 * scheduled (pool and its queue full), the stream is ended without further events.
 *
 * <p>Limitation: a write already in progress cannot be interrupted; it holds one
 * writer thread until the servlet container completes or fails it (container
 * socket write timeout). Many simultaneously stalled clients can therefore occupy
 * the whole pool; other streams then wait in the bounded queue or are rejected.
 */
@Service
public class RagStreamService implements SmartLifecycle, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(RagStreamService.class);

    /** Upper bound on buffered model output for one answer (~25x max-completion-tokens). */
    static final int MAX_RAW_CHARS = 100_000;

    /** Servlet async timeout beyond the stream deadline; a backstop only. */
    static final Duration TRANSPORT_GRACE = Duration.ofSeconds(5);

    /** Events one drain writes before yielding its writer thread to other streams. */
    static final int DRAIN_BATCH = 32;

    /** How long shutdown waits for terminal events to be flushed. */
    static final Duration SHUTDOWN_FLUSH = Duration.ofSeconds(2);

    /** Phase I: a thinking heartbeat starts after this long without visible text ... */
    static final Duration THINKING_QUIET = Duration.ofSeconds(2);
    /** ... and repeats this often, so the client's clock keeps moving. */
    static final Duration THINKING_BEAT = Duration.ofSeconds(1);

    static final String CODE_IDLE = "STREAM_IDLE_TIMEOUT";
    static final String CODE_TIMEOUT = "STREAM_TIMEOUT";
    static final String CODE_LLM = "LLM_UNAVAILABLE";
    static final String CODE_EMPTY = "LLM_EMPTY_RESPONSE";
    static final String CODE_TOO_LONG = "ANSWER_TOO_LONG";
    static final String CODE_TOO_SLOW = "CLIENT_TOO_SLOW";
    static final String CODE_SHUTDOWN = "SERVER_SHUTTING_DOWN";
    static final String CODE_INTERNAL = "INTERNAL_SERVER_ERROR";

    /**
     * Destination of the events of one stream (implemented over SseEmitter by the web layer).
     * Calls for one stream are never concurrent; they run on writer threads.
     */
    public interface Sink {

        /** Writes one event (may block on the network); throws when the client is gone. */
        void send(RagStreamEvent event) throws IOException;

        /** Ends the response after the terminal event. Must not throw. */
        void complete();
    }

    /** Lets the transport report that the stream ended from its side. */
    public interface Handle {

        /** Client disconnected or the transport failed: stop and cancel the provider. */
        void cancel();

        /** The servlet async timeout fired (backstop for the stream deadline). */
        void transportTimeout();
    }

    private final RagService ragService;
    private final CitationExtractor citations;
    /** Part 12: answer-route counter for completed streams (never fails a stream). */
    private final CodeSentinelMetrics metrics;
    private final RagStreamProperties props;
    private final Scheduler scheduler;
    private final Executor writer;
    private final ExecutorService ownedWriter;
    /** Phase I: runs the preparation of admitted requests (virtual threads in production). */
    private final Executor preparer;
    private final ExecutorService ownedPreparer;

    private final Set<Session> active = ConcurrentHashMap.newKeySet();
    private final AtomicInteger rejectedSchedules = new AtomicInteger();
    private final AtomicInteger slowClientFailures = new AtomicInteger();
    private volatile boolean running;
    private volatile boolean shuttingDown;

    /** Without Part 12 metrics. */
    public RagStreamService(RagService ragService, CitationExtractor citations, RagStreamProperties props) {
        this(ragService, citations, props, CodeSentinelMetrics.NOOP);
    }

    @Autowired
    public RagStreamService(RagService ragService, CitationExtractor citations, RagStreamProperties props,
                            CodeSentinelMetrics metrics) {
        this(ragService, citations, props, Schedulers.parallel(), newWriterPool(props), true, metrics,
                Executors.newVirtualThreadPerTaskExecutor());
    }

    /** Test constructor: virtual time, writes run on the calling thread. */
    RagStreamService(RagService ragService, CitationExtractor citations,
                     RagStreamProperties props, Scheduler scheduler) {
        this(ragService, citations, props, scheduler, Runnable::run, false, CodeSentinelMetrics.NOOP, Runnable::run);
    }

    /** Test constructor: virtual time and a caller-supplied writer executor. */
    RagStreamService(RagService ragService, CitationExtractor citations,
                     RagStreamProperties props, Scheduler scheduler, Executor writer) {
        this(ragService, citations, props, scheduler, writer, false, CodeSentinelMetrics.NOOP, Runnable::run);
    }

    /** Test constructor: real or virtual time, caller-supplied writer and preparation executors. */
    RagStreamService(RagService ragService, CitationExtractor citations, RagStreamProperties props,
                     Scheduler scheduler, Executor writer, Executor preparer) {
        this(ragService, citations, props, scheduler, writer, false, CodeSentinelMetrics.NOOP, preparer);
    }

    private RagStreamService(RagService ragService, CitationExtractor citations, RagStreamProperties props,
                             Scheduler scheduler, Executor writer, boolean owned, CodeSentinelMetrics metrics,
                             Executor preparer) {
        this.preparer = preparer;
        this.ownedPreparer = owned && preparer instanceof ExecutorService es ? es : null;
        this.metrics = metrics == null ? CodeSentinelMetrics.NOOP : metrics;
        this.ragService = ragService;
        this.citations = citations;
        this.props = props;
        this.scheduler = scheduler;
        this.writer = writer;
        this.ownedWriter = owned ? (ExecutorService) writer : null;
    }

    /** Fixed-size pool with a bounded task queue; rejects instead of growing. */
    static ThreadPoolExecutor newWriterPool(RagStreamProperties props) {
        AtomicInteger n = new AtomicInteger();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                props.writerThreads(), props.writerThreads(),
                60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(props.writerQueueCapacity()),
                r -> {
                    Thread t = new Thread(r, "sse-writer-" + n.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /** Phase I: the deadline counts from admission (the same instant {@link RagService.Prepared} keeps). */
    public Duration remaining(RagService.Admission admission) {
        return props.maxDuration().minusNanos(System.nanoTime() - admission.startNanos());
    }

    /** Phase I: servlet async timeout for a stream that starts from an admission. */
    public long transportTimeoutMillis(RagService.Admission admission) {
        Duration left = remaining(admission);
        if (left.isNegative()) {
            left = Duration.ZERO;
        }
        return left.plus(TRANSPORT_GRACE).toMillis();
    }

    /** Time left until this request's deadline (max-duration from the start of preparation). */
    public Duration remaining(RagService.Prepared prepared) {
        return props.maxDuration().minusNanos(System.nanoTime() - prepared.startNanos());
    }

    /** Servlet async timeout for this request: slightly after the stream's own deadline. */
    public long transportTimeoutMillis(RagService.Prepared prepared) {
        Duration left = remaining(prepared);
        if (left.isNegative()) {
            left = Duration.ZERO;
        }
        return left.plus(TRANSPORT_GRACE).toMillis();
    }

    /**
     * Starts streaming a prepared answer into {@code sink}. Never throws for
     * provider problems; those become an {@code error} event.
     */
    public Handle start(RagService.Prepared prepared, Sink sink) {
        Session session = new Session(prepared, sink);
        session.run();
        return session;
    }

    /**
     * Phase I: starts a stream for an admitted request and prepares the answer AFTER the response started, sending
     * {@code status} events (understanding, rewriting, searching, reading, thinking, writing). A preparation failure
     * becomes the {@code error} event with the same code and message as the HTTP error it used to be.
     */
    public Handle start(RagService.Admission admission, Sink sink) {
        Session session = new Session(admission, sink);
        session.prepareThenRun(admission);
        return session;
    }

    /** Streams not yet fully finished (provider, timers or pending writes still held). */
    public int activeStreams() {
        return active.size();
    }

    /** Streams ended because no writer could be scheduled. */
    public int rejectedSchedules() {
        return rejectedSchedules.get();
    }

    /** Streams ended because the client fell too far behind. */
    public int slowClientFailures() {
        return slowClientFailures.get();
    }

    // ---- lifecycle: end open streams before the web server stops ------------------

    @Override
    public void start() {
        shuttingDown = false;
        running = true;
    }

    @Override
    public void stop() {
        shuttingDown = true;
        running = false;
        for (Session s : List.copyOf(active)) {
            s.fail(CODE_SHUTDOWN, "The server is restarting. Please try again.", "shutdown");
        }
        // Give queued terminal events a short, bounded chance to reach clients.
        long deadline = System.nanoTime() + SHUTDOWN_FLUSH.toNanos();
        while (!active.isEmpty() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        for (Session s : List.copyOf(active)) {
            s.cancel();     // could not flush in time: drop pending writes
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Stops the owned writer pool; in-progress writes are interrupted where the container allows. */
    @Override
    public void destroy() {
        if (ownedWriter != null) {
            ownedWriter.shutdownNow();
        }
        if (ownedPreparer != null) {
            ownedPreparer.shutdownNow();
        }
    }

    // ---- one stream ---------------------------------------------------------------

    private enum Kind { CHUNK, HEARTBEAT, COMPLETE, IDLE, DEADLINE, ERROR }

    private record Signal(Kind kind, ChatResponse response, Throwable error) {

        static final Signal HEARTBEAT = new Signal(Kind.HEARTBEAT, null, null);
        static final Signal COMPLETE = new Signal(Kind.COMPLETE, null, null);
        static final Signal IDLE = new Signal(Kind.IDLE, null, null);
        static final Signal DEADLINE = new Signal(Kind.DEADLINE, null, null);

        static Signal chunk(ChatResponse r) {
            return new Signal(Kind.CHUNK, r, null);
        }

        static Signal error(Throwable e) {
            return new Signal(Kind.ERROR, null, e);
        }

        boolean terminal() {
            return kind != Kind.CHUNK && kind != Kind.HEARTBEAT;
        }
    }

    private final class Session implements Handle {

        private final String requestId = UUID.randomUUID().toString();
        private RagService.Prepared prepared;
        private final Sink sink;
        private StreamingTextGate gate;
        // Phase I: known from admission, before the answer is prepared
        private final Long userId;
        private final Long repoId;
        private final long startNanos;
        /** Set once visible text was sent (the writing step); ends the thinking heartbeat. */
        private volatile boolean wroteText;
        private volatile Disposable thinkingBeat;

        /** Set once the stream has decided how it ends (terminal queued, cancelled or failed). */
        private final AtomicBoolean terminated = new AtomicBoolean();
        /** Set once the stream is fully finished and removed from {@link #active}. */
        private final AtomicBoolean closed = new AtomicBoolean();
        private final Disposable.Swap subscription = Disposables.swap();

        // Outbox, guarded by itself.
        private final ArrayDeque<RagStreamEvent> outbox = new ArrayDeque<>();
        private boolean draining;
        private boolean terminalQueued;
        private boolean writable = true;

        // Touched only from the serialized signal pipeline.
        private int rawChars;
        private int tokenEvents;
        private String model;
        private UsageInfo usage;
        private boolean lengthFinish;
        private volatile String outcome = "open";

        // Evaluation trace; NOOP in production, where every trace hook below is skipped.
        private RagTrace trace = RagTrace.NOOP;
        private boolean tracing;

        Session(RagService.Prepared prepared, Sink sink) {
            this.sink = sink;
            this.userId = prepared.userId();
            this.repoId = prepared.repoId();
            this.startNanos = prepared.startNanos();
            attach(prepared);
        }

        Session(RagService.Admission admission, Sink sink) {
            this.sink = sink;
            this.userId = admission.userId;
            this.repoId = admission.repoId;
            this.startNanos = admission.startNanos();
        }

        private void attach(RagService.Prepared p) {
            this.prepared = p;
            this.gate = new StreamingTextGate(citations, p.excerptCount());
            this.trace = p.trace();
            this.tracing = trace.enabled();
        }

        private long elapsedMs() {
            return (System.nanoTime() - startNanos) / 1_000_000;
        }

        private void status(String stage, RagStreamEvent.Status.Detail detail) {
            enqueue(new RagStreamEvent.Status(stage, detail, elapsedMs()));
        }

        /** Phase I: understanding at once, then the preparation steps on the preparation executor, then run(). */
        void prepareThenRun(RagService.Admission admission) {
            active.add(this);
            if (shuttingDown) {
                fail(CODE_SHUTDOWN, "The server is restarting. Please try again.", "shutdown");
                return;
            }
            status(RagStreamEvent.Status.UNDERSTANDING, null);
            RagProgress progress = new RagProgress() {
                @Override
                public void rewriting() {
                    status(RagStreamEvent.Status.REWRITING, null);
                }

                @Override
                public void searching() {
                    status(RagStreamEvent.Status.SEARCHING, null);
                }

                @Override
                public void reading(int excerpts, int files) {
                    status(RagStreamEvent.Status.READING, new RagStreamEvent.Status.Detail(excerpts, files));
                }
            };
            try {
                preparer.execute(() -> prepareAndStream(admission, progress));
            } catch (RejectedExecutionException e) {
                fail(CODE_INTERNAL, "An unexpected error occurred.", "prepare_rejected");
            }
        }

        private void prepareAndStream(RagService.Admission admission, RagProgress progress) {
            RagService.Prepared p;
            try {
                p = ragService.prepareAdmitted(admission, progress);
            } catch (ApiException e) {
                // the same code and message the HTTP error had before Phase I (budget, embedding, provider ...)
                fail(e.getCode(), e.getMessage(), "prepare_failed");
                return;
            } catch (DataIntegrityViolationException e) {
                fail("DATABASE_CONFLICT", "Database constraint violation. Resource may already exist.", "prepare_failed");
                return;
            } catch (RuntimeException e) {
                log.error("RAG stream preparation failed requestId={} errorType={}", requestId,
                        RagService.errorTypes(e));
                fail("INTERNAL_SERVER_ERROR", "An unexpected error occurred", "prepare_failed");
                return;
            }
            if (terminated.get()) {
                // the client left (or the server stopped) while the answer was prepared: just end its trace
                if (p.trace().enabled()) {
                    p.trace().complete();
                }
                return;
            }
            attach(p);
            run();
        }

        void run() {

            active.add(this);

            if (shuttingDown) {
                fail(CODE_SHUTDOWN, "The server is restarting. Please try again.", "shutdown");
                return;
            }

            if (!enqueue(RagStreamEvent.Meta.of(requestId, prepared.retrievalStats()))) {
                return;
            }

            if (prepared.isShortCircuited()) {
                // answered without generation: the final answer goes out as the done event, labelled with its route
                // (Part 10 answeredBy: not_found_gate, cache, semantic_cache or symbol_index, as set by RagService)
                finish(RagStreamEvent.Done.of(prepared.notFoundAnswer()), prepared.notFoundAnswer().answeredBy());
                return;
            }

            Duration left = remaining(prepared);
            if (left.isZero() || left.isNegative()) {
                fail(CODE_TIMEOUT, "The answer took too long. Please try again.", "deadline");
                return;
            }

            // Phase I: the model call starts; until the first visible text a heartbeat keeps the client's clock
            // moving (after 2 s, every second), with the elapsed time only.
            status(RagStreamEvent.Status.THINKING, null);
            thinkingBeat = Flux.interval(THINKING_QUIET, THINKING_BEAT, scheduler)
                    .subscribe(i -> {
                        if (!wroteText && !terminated.get()) {
                            status(RagStreamEvent.Status.THINKING, null);
                        }
                    });

            // Idle timeout restarts on every provider chunk only (heartbeats are a separate source).
            Flux<Signal> provider = ragService.streamGeneration(prepared)
                    .map(Signal::chunk)
                    .timeout(props.idleTimeout(), Flux.just(Signal.IDLE), scheduler)
                    .concatWith(Mono.just(Signal.COMPLETE))
                    .onErrorResume(e -> Mono.just(Signal.error(e)));

            Flux<Signal> heartbeats = Flux.interval(props.heartbeatInterval(), props.heartbeatInterval(), scheduler)
                    .map(i -> Signal.HEARTBEAT)
                    .onBackpressureDrop();

            Mono<Signal> deadline = Mono.delay(left, scheduler).map(i -> Signal.DEADLINE);

            Disposable d = Flux.merge(provider, heartbeats, deadline)
                    .takeUntil(Signal::terminal)
                    .subscribe(this::onSignal, this::onPipelineError);

            // If the stream already ended (e.g. synchronous provider, client gone), this disposes d.
            subscription.update(d);
            if (terminated.get()) {
                subscription.dispose();
            }
        }

        private void onSignal(Signal s) {
            if (terminated.get()) {
                return;
            }
            try {
                switch (s.kind()) {
                    case CHUNK -> onChunk(s.response());
                    case HEARTBEAT -> heartbeat();
                    case COMPLETE -> onProviderComplete();
                    case IDLE -> fail(CODE_IDLE, "The AI model stopped responding. Please try again.", "idle_timeout");
                    case DEADLINE -> fail(CODE_TIMEOUT, "The answer took too long. Please try again.", "deadline");
                    case ERROR -> {
                        // Part 10: a budget refusal at subscription (no provider request was made) keeps its own
                        // code: daily budget used up, or accounting unavailable (fail closed).
                        if (s.error() instanceof DailyBudgetExceededException e) {
                            log.info("RAG stream refused by daily token budget requestId={} userId={}",
                                    requestId, prepared.userId());
                            fail(e.getCode(), DailyBudgetExceededException.MESSAGE, "budget_exceeded");
                            return;
                        }
                        if (s.error() instanceof BudgetUnavailableException e) {
                            log.warn("RAG stream refused: token budget unavailable requestId={}", requestId);
                            fail(e.getCode(), BudgetUnavailableException.MESSAGE, "budget_unavailable");
                            return;
                        }
                        // Exception types only: provider messages can echo keys or request details.
                        log.error("LLM stream failed requestId={} userId={} repoId={} errorType={}",
                                requestId, prepared.userId(), prepared.repoId(),
                                RagService.errorTypes(s.error()));
                        if (RagService.isProviderAuthFailure(s.error())) {
                            // a rejected API key: retrying can't help, say what is wrong
                            fail(RagService.AI_NOT_CONFIGURED, RagService.AI_NOT_CONFIGURED_MESSAGE, "provider_auth");
                            return;
                        }
                        fail(CODE_LLM, "The AI model is temporarily unavailable. Please try again.", "provider_error");
                    }
                }
            } catch (RuntimeException e) {
                log.error("RAG stream processing failed requestId={} errorType={}",
                        requestId, RagService.errorTypes(e));
                fail(CODE_INTERNAL, "An unexpected error occurred.", "internal_error");
            }
        }

        private void onPipelineError(Throwable e) {
            log.error("RAG stream pipeline failed requestId={} errorType={}", requestId, RagService.errorTypes(e));
            fail(CODE_INTERNAL, "An unexpected error occurred.", "internal_error");
        }

        private void onChunk(ChatResponse response) {

            if (tracing) {
                traceProviderChunk(response);
            }

            captureMetadata(response);

            String text = textOf(response);
            if (text == null) {
                return;
            }

            rawChars += text.length();
            if (rawChars > MAX_RAW_CHARS) {
                fail(CODE_TOO_LONG, "The answer was too long to complete.", "too_long");
                return;
            }

            String delta = gate.accept(text);
            if (!delta.isEmpty()) {
                writingStarts();
                tokenEvents++;
                enqueue(new RagStreamEvent.Token(delta));
            }
        }

        /** Phase I: the first visible text: the writing step, and the thinking heartbeat ends. */
        private void writingStarts() {
            if (!wroteText) {
                wroteText = true;
                stopThinkingBeat();
                status(RagStreamEvent.Status.WRITING, null);
            }
        }

        private void stopThinkingBeat() {
            Disposable beat = thinkingBeat;
            if (beat != null) {
                beat.dispose();
            }
        }

        /** A heartbeat is only needed when nothing else is waiting to be written. */
        private void heartbeat() {
            synchronized (outbox) {
                if (!outbox.isEmpty()) {
                    return;
                }
            }
            enqueue(new RagStreamEvent.Heartbeat());
        }

        private void onProviderComplete() {

            // Issue 7, same rule as /api/chat: stopped at the output limit before any text = ANSWER_TOO_LONG.
            if (lengthFinish && (!gate.sawText() || gate.rawText().isBlank())) {
                metrics.chatTruncated(CodeSentinelMetrics.CHANNEL_STREAM, false);
                fail(RagService.ANSWER_TOO_LONG, RagService.ANSWER_TOO_LONG_MESSAGE, "too_long_no_text");
                return;
            }

            if (!gate.sawText()) {
                fail(CODE_EMPTY, "The AI model returned an empty response.", "empty_response");
                return;
            }
            if (lengthFinish) {
                metrics.chatTruncated(CodeSentinelMetrics.CHANNEL_STREAM, true);
            }

            // Same input as the blocking path: the complete output, trimmed.
            ChatAnswer answer = ragService.finalizeAnswer(prepared, gate.rawText().trim(), model, usage, lengthFinish);

            String rest = gate.finish(answer.found(), answer.answer());
            if (!gate.consistent()) {
                // Should be impossible; done.answer below is authoritative regardless.
                log.warn("RAG stream gate inconsistency requestId={}", requestId);
            }
            if (!rest.isEmpty()) {
                writingStarts();
                tokenEvents++;
                if (!enqueue(new RagStreamEvent.Token(rest))) {
                    return;
                }
            }

            finish(RagStreamEvent.Done.of(answer), "done");
        }

        /**
         * Provider-side marks and usage, before the text gate. Usage of every chunk is passed
         * on; the recording trace keeps the most informative record of this one invocation
         * (a usage-only terminal chunk's REPORTED usage beats the all-zero placeholders of
         * earlier chunks). No usage at all stays MISSING; never zero.
         */
        private void traceProviderChunk(ChatResponse response) {
            trace.streamMark(StreamMark.PROVIDER_FIRST_CHUNK);
            String text = textOf(response);
            if (text != null && !text.isEmpty()) {
                trace.streamMark(StreamMark.PROVIDER_FIRST_TEXT);
            }
            ChatResponseMetadata md = response == null ? null : response.getMetadata();
            if (md != null) {
                trace.chatUsage(SpringAiUsage.chat(md.getUsage()));
                String m = md.getModel();
                if (m != null && !m.isBlank()) {
                    trace.responseModel(m);
                }
            }
        }

        /** Safe code and outcome of a stream that did not complete normally. First outcome wins. */
        private void traceEnd(Outcome o, String code) {
            if (tracing) {
                if (code != null) {
                    trace.failure(code);
                }
                trace.outcome(o);
            }
        }

        /** Keeps the latest real model name and usage. Never invents token counts. */
        private void captureMetadata(ChatResponse response) {

            // Issue 7: the finish reason arrives on the last content chunk; "length" = cut at max_completion_tokens.
            if (RagService.isLengthFinish(RagService.finishReason(response))) {
                lengthFinish = true;
            }

            ChatResponseMetadata md = response.getMetadata();
            if (md == null) {
                return;
            }

            String m = md.getModel();
            if (m != null && !m.isBlank()) {
                model = m;
            }

            Usage u = md.getUsage();
            if (u == null || u instanceof EmptyUsage) {
                return;
            }
            Integer prompt = u.getPromptTokens();
            Integer completion = u.getCompletionTokens();
            Integer total = u.getTotalTokens();
            if (total != null && total > 0) {
                usage = new UsageInfo(prompt, completion, total);
            }
        }

        // ---- outbox (never blocks the caller) ------------------------------------------

        /**
         * Queues a non-terminal event. Returns false if the stream is no longer open.
         * A full buffer ends the stream with {@code CLIENT_TOO_SLOW}.
         */
        private boolean enqueue(RagStreamEvent event) {
            boolean overflow = false;
            boolean schedule = false;
            synchronized (outbox) {
                if (terminated.get() || !writable) {
                    return false;
                }
                if (outbox.size() >= props.streamBufferEvents()) {
                    overflow = true;
                } else {
                    outbox.addLast(event);
                    schedule = claimDrain();
                }
            }
            if (overflow) {
                slowClient();
                return false;
            }
            if (schedule) {
                submitDrain();
            }
            // False if scheduling (or an inline write) already ended the stream.
            return !terminated.get();
        }

        /** Caller holds the outbox lock. */
        private boolean claimDrain() {
            if (draining) {
                return false;
            }
            draining = true;
            return true;
        }

        private void submitDrain() {
            try {
                writer.execute(this::drain);
            } catch (RejectedExecutionException e) {
                writerRejected();
            }
        }

        /** Writes up to {@link #DRAIN_BATCH} events in order, then yields the writer thread. */
        private void drain() {
            for (int written = 0; written < DRAIN_BATCH; written++) {
                RagStreamEvent next;
                synchronized (outbox) {
                    next = writable ? outbox.pollFirst() : null;
                    if (next == null) {
                        draining = false;
                        return;
                    }
                }
                try {
                    sink.send(next);
                } catch (IOException | RuntimeException e) {
                    clientGone();
                    return;
                }
                if (next instanceof RagStreamEvent.Done || next instanceof RagStreamEvent.Failure) {
                    synchronized (outbox) {
                        writable = false;
                        outbox.clear();
                        draining = false;
                    }
                    sink.complete();
                    close();
                    return;
                }
            }
            // More may be pending: give other streams a turn.
            boolean more;
            synchronized (outbox) {
                more = writable && !outbox.isEmpty();
                if (!more) {
                    draining = false;
                }
            }
            if (more) {
                submitDrain();
            }
        }

        // ---- ending -------------------------------------------------------------------

        private void finish(RagStreamEvent.Done done, String why) {
            terminal(done, why);
        }

        void fail(String code, String message, String why) {
            terminal(new RagStreamEvent.Failure(code, message), why);
        }

        /** Queues exactly one terminal event after any pending events, and releases the provider. */
        private void terminal(RagStreamEvent event, String why) {
            if (!terminated.compareAndSet(false, true)) {
                return;
            }
            outcome = why;
            if (event instanceof RagStreamEvent.Done done) {
                // Part 12: exactly once per answered stream (the compareAndSet above), by answer route
                metrics.chatAnswered(done.answeredBy(), CodeSentinelMetrics.CHANNEL_STREAM);
            }
            if (tracing && event instanceof RagStreamEvent.Failure f) {
                traceEnd(switch (f.code()) {
                    case CODE_IDLE, CODE_TIMEOUT -> Outcome.TIMEOUT;
                    case CODE_SHUTDOWN -> Outcome.CANCELLED;
                    default -> Outcome.FAILED;
                }, f.code());
            }
            release();
            boolean schedule;
            synchronized (outbox) {
                if (!writable) {
                    return;
                }
                terminalQueued = true;
                outbox.addLast(event);      // terminal events may exceed the buffer by one
                schedule = claimDrain();
            }
            if (schedule) {
                submitDrain();
            }
        }

        /**
         * The client cannot keep up: drop undelivered events and end with an explicit error.
         * An undelivered {@code meta} is kept (it is always the first event), so the
         * documented order meta-then-terminal holds even if no write has started yet.
         */
        private void slowClient() {
            if (!terminated.compareAndSet(false, true)) {
                return;
            }
            outcome = "client_too_slow";
            traceEnd(Outcome.FAILED, CODE_TOO_SLOW);
            slowClientFailures.incrementAndGet();
            release();
            boolean schedule;
            synchronized (outbox) {
                outbox.removeIf(e -> !(e instanceof RagStreamEvent.Meta));
                terminalQueued = true;
                outbox.addLast(new RagStreamEvent.Failure(CODE_TOO_SLOW,
                        "The connection was too slow to receive the answer. Please try again."));
                schedule = claimDrain();
            }
            if (schedule) {
                submitDrain();
            }
        }

        /** No writer could be scheduled: nothing more can be sent safely. */
        private void writerRejected() {
            rejectedSchedules.incrementAndGet();
            boolean first = terminated.compareAndSet(false, true);
            if (first || "open".equals(outcome)) {
                outcome = "writer_rejected";
            } else {
                outcome = outcome + "+writer_rejected";
            }
            traceEnd(Outcome.FAILED, "WRITER_REJECTED");
            release();
            synchronized (outbox) {
                writable = false;
                outbox.clear();
                draining = false;
            }
            // No drain is running for this stream, so completing cannot contend with a write.
            sink.complete();
            close();
        }

        private void clientGone() {
            terminated.set(true);
            outcome = "open".equals(outcome) || !terminalQueued ? "client_gone" : outcome + "+client_gone";
            traceEnd(Outcome.CANCELLED, "CLIENT_GONE");
            release();
            synchronized (outbox) {
                writable = false;
                outbox.clear();
                draining = false;
            }
            sink.complete();
            close();
        }

        @Override
        public void cancel() {
            if (terminated.compareAndSet(false, true)) {
                outcome = "cancelled";
            }
            traceEnd(Outcome.CANCELLED, "CANCELLED");
            release();
            synchronized (outbox) {
                writable = false;
                outbox.clear();
            }
            close();
        }

        @Override
        public void transportTimeout() {
            fail(CODE_TIMEOUT, "The answer took too long. Please try again.", "transport_timeout");
        }

        /** Cancels the provider subscription, heartbeats, idle timer and deadline. Idempotent. */
        private void release() {
            subscription.dispose();
            stopThinkingBeat();
        }

        /** Final bookkeeping, exactly once. */
        private void close() {
            if (closed.compareAndSet(false, true)) {
                active.remove(this);
                if (tracing) {
                    // Milestone 1: the stream is completely over (every terminal path ends here exactly once):
                    // finish the trace and emit its single diagnostic event, then correlate the summary line.
                    trace.complete();
                    log.info("RAG stream requestId={} traceId={} userId={} repoId={} outcome={} tokenEvents={} rawChars={}",
                            requestId, trace.traceId(), userId, repoId, outcome, tokenEvents, rawChars);
                } else {
                    log.info("RAG stream requestId={} userId={} repoId={} outcome={} tokenEvents={} rawChars={}",
                            requestId, userId, repoId, outcome, tokenEvents, rawChars);
                }
            }
        }
    }

    /** Text of the first generation, or null for metadata-only / empty chunks. */
    static String textOf(ChatResponse response) {
        if (response == null) {
            return null;
        }
        List<Generation> results = response.getResults();
        if (results == null || results.isEmpty()) {
            return null;
        }
        Generation g = results.get(0);
        if (g == null) {
            return null;
        }
        AssistantMessage out = g.getOutput();
        return out == null ? null : out.getText();
    }
}
