package io.github.syedayan990.codesentinel.rag.trace;

import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.CallKind;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Channel;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Endpoint;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Outcome;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.Stage;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.StreamMark;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Collecting trace used only by the evaluation harness. All methods are synchronized, so
 * stream callbacks on provider/writer threads and the caller thread can write safely.
 *
 * <p><b>Logical call accounting is per invocation.</b> Each {@link #providerCallStarting}
 * opens one invocation of that kind; usage callbacks only update the usage of the open
 * invocation, choosing the most informative record (REPORTED over EMPTY_USAGE over MISSING;
 * the latest REPORTED wins). So:
 * <ul>
 *   <li>several usage updates for one streaming call are still one call;</li>
 *   <li>MISSING followed by REPORTED is one call with REPORTED usage;</li>
 *   <li>no invocation of a kind means zero calls and NOT_APPLICABLE usage;</li>
 *   <li>an invocation that failed before any usage arrived is one call with MISSING usage;</li>
 *   <li>a vetoed invocation (the pre-call listener threw) is not counted.</li>
 * </ul>
 * Usage reported without an open invocation is never counted; it is recorded as an
 * accounting anomaly so tests and reports can detect instrumentation bugs.
 *
 * <p>Stage times accumulate; stream marks keep the first occurrence only; the first outcome wins.
 */
public final class RecordingRagTrace implements RagTrace {

    /** Optional pre-invocation hook (budget reservation). Throwing vetoes the call. */
    @FunctionalInterface
    public interface PreCallListener {
        void beforeCall(CallKind kind, long inputTokenUpperBound);
    }

    /** Upper bound for every candidate / excerpt list kept by a trace (no unbounded allocation). */
    public static final int MAX_LIST_SIZE = 50;

    private final LongSupplier nanoClock;
    private final PreCallListener listener;
    private final long startNanos;
    /** Correlation id, endpoint and the one-shot completion listener (all null in the eval harness). */
    private final String traceId;
    private final Endpoint endpoint;
    private final Consumer<TraceSnapshot> onComplete;
    private final AtomicBoolean completed = new AtomicBoolean();
    private final Map<Channel, List<CandidateRef>> channels = new EnumMap<>(Channel.class);
    private Long repoId;
    private String indexedCommit;
    private RetrievalCounts retrievalCounts;
    private RetrievalLimits retrievalLimits;

    private final Map<Stage, Long> stageNanos = new EnumMap<>(Stage.class);
    private final Map<StreamMark, Long> marksNanos = new EnumMap<>(StreamMark.class);
    private final Map<CallKind, List<Invocation>> invocations = new EnumMap<>(CallKind.class);
    private List<CandidateRef> ranked = List.of();
    private List<CandidateRef> sent = List.of();
    private String responseModel;
    private String embeddingModel;
    private String gateReason;
    private String grounding;
    private String failureCode;
    private Outcome outcome;
    private Long totalNanos;
    private int accountingAnomalies;

    private static final class Invocation {
        final long inputTokenUpperBound;
        UsageRecord usage = UsageRecord.missing();

        Invocation(long bound) {
            this.inputTokenUpperBound = bound;
        }
    }

    public RecordingRagTrace() {
        this(System::nanoTime, null);
    }

    public RecordingRagTrace(PreCallListener listener) {
        this(System::nanoTime, listener);
    }

    public RecordingRagTrace(LongSupplier nanoClock, PreCallListener listener) {
        this(nanoClock, listener, null, null, null);
    }

    /**
     * Development trace of a real request: {@code onComplete} receives the snapshot exactly once, on the first
     * {@link #complete()}. It must not throw; if it does, the exception is swallowed (diagnostics never fail a request).
     */
    public RecordingRagTrace(LongSupplier nanoClock, PreCallListener listener, String traceId, Endpoint endpoint,
                             Consumer<TraceSnapshot> onComplete) {
        this.nanoClock = nanoClock;
        this.listener = listener;
        this.traceId = traceId;
        this.endpoint = endpoint;
        this.onComplete = onComplete;
        this.startNanos = nanoClock.getAsLong();
        for (CallKind k : CallKind.values()) {
            invocations.put(k, new ArrayList<>());
        }
    }

    @Override public boolean enabled() { return true; }

    @Override
    public synchronized void stage(Stage stage, long nanos) {
        if (nanos < 0) {
            throw new IllegalArgumentException("negative duration for " + stage);
        }
        stageNanos.merge(stage, nanos, Long::sum);
    }

    @Override public synchronized void rankedCandidates(List<CandidateRef> list) { ranked = bounded(list); }

    @Override public synchronized void sentExcerpts(List<CandidateRef> list) { sent = bounded(list); }

    @Override public String traceId() { return traceId; }

    @Override
    public synchronized void repository(Long repo, String commit) {
        repoId = repo;
        indexedCommit = commit;
    }

    @Override
    public synchronized void channelCandidates(Channel channel, List<CandidateRef> list) {
        if (channel != null) {
            channels.put(channel, bounded(list));
        }
    }

    @Override
    public synchronized void retrievalCounts(int vectorHits, int keywordHits, int identifierHits, Double bestDistance) {
        retrievalCounts = new RetrievalCounts(vectorHits, keywordHits, identifierHits, bestDistance);
    }

    @Override
    public synchronized void retrievalLimits(int vectorTopK, int keywordTopK, int finalTopK, double maxDistance) {
        retrievalLimits = new RetrievalLimits(vectorTopK, keywordTopK, finalTopK, maxDistance);
    }

    /** Immutable copy of at most {@link #MAX_LIST_SIZE} elements (null-safe). */
    static List<CandidateRef> bounded(List<CandidateRef> list) {
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        return List.copyOf(list.size() <= MAX_LIST_SIZE ? list : list.subList(0, MAX_LIST_SIZE));
    }

    @Override
    public void providerCallStarting(CallKind kind, long inputTokenUpperBound) {
        if (inputTokenUpperBound < 1) {
            throw new IllegalArgumentException("input token bound must be >= 1");
        }
        // Outside the lock: the listener may do I/O (durable reservation) and may throw (veto).
        if (listener != null) {
            listener.beforeCall(kind, inputTokenUpperBound);
        }
        synchronized (this) {
            invocations.get(kind).add(new Invocation(inputTokenUpperBound));
        }
    }

    @Override public synchronized void embeddingUsage(UsageRecord usage) { usage(CallKind.EMBEDDING, usage); }

    @Override public synchronized void chatUsage(UsageRecord usage) { usage(CallKind.CHAT, usage); }

    private void usage(CallKind kind, UsageRecord usage) {
        List<Invocation> list = invocations.get(kind);
        if (usage == null || list.isEmpty() || usage.status() == UsageStatus.NOT_APPLICABLE) {
            accountingAnomalies++;
            return;
        }
        Invocation current = list.get(list.size() - 1);
        if (rank(usage) >= rank(current.usage)) {
            current.usage = usage;
        }
    }

    private static int rank(UsageRecord u) {
        return switch (u.status()) {
            case REPORTED -> 3;
            case EMPTY_USAGE -> 2;
            case MISSING -> 1;
            case NOT_APPLICABLE -> 0;
        };
    }

    @Override public synchronized void responseModel(String model) { responseModel = model; }

    @Override public synchronized void embeddingModel(String model) { embeddingModel = model; }

    @Override public synchronized void gateReason(String reasonCode) { gateReason = reasonCode; }

    @Override public synchronized void grounding(String outcomeName) { grounding = outcomeName; }

    /** The first failure code wins (later codes are usually consequences). */
    @Override
    public synchronized void failure(String safeCode) {
        if (failureCode == null) {
            failureCode = safeCode;
        }
    }

    @Override
    public synchronized void streamMark(StreamMark mark) {
        marksNanos.putIfAbsent(mark, nanoClock.getAsLong() - startNanos);
    }

    /** The first outcome wins, so a late cancel signal cannot overwrite a completed result. */
    @Override
    public synchronized void outcome(Outcome value) {
        if (outcome == null) {
            outcome = value;
        }
    }

    @Override
    public synchronized void finish() {
        if (totalNanos == null) {
            totalNanos = nanoClock.getAsLong() - startNanos;
        }
    }

    /** Finishes, then hands the snapshot to the completion listener exactly once (outside the lock). */
    @Override
    public void complete() {
        finish();
        if (!completed.compareAndSet(false, true) || onComplete == null) {
            return;
        }
        try {
            onComplete.accept(snapshot());
        } catch (RuntimeException ignored) {
            // Diagnostics must never change the outcome of the request.
        }
    }

    public synchronized TraceSnapshot snapshot() {
        Map<Stage, Long> stageMs = new EnumMap<>(Stage.class);
        stageNanos.forEach((k, v) -> stageMs.put(k, v / 1_000_000));
        Map<StreamMark, Long> markMs = new EnumMap<>(StreamMark.class);
        marksNanos.forEach((k, v) -> markMs.put(k, v / 1_000_000));
        return new TraceSnapshot(Map.copyOf(stageMs), Map.copyOf(markMs),
                totalNanos == null ? null : totalNanos / 1_000_000,
                ranked, sent,
                usageOf(CallKind.EMBEDDING), usageOf(CallKind.CHAT),
                invocations.get(CallKind.EMBEDDING).size(), invocations.get(CallKind.CHAT).size(),
                boundOf(CallKind.EMBEDDING), boundOf(CallKind.CHAT),
                responseModel, embeddingModel, gateReason, grounding, failureCode, outcome, accountingAnomalies,
                traceId, endpoint, repoId, indexedCommit,
                channels.getOrDefault(Channel.VECTOR, List.of()),
                channels.getOrDefault(Channel.KEYWORD, List.of()),
                channels.getOrDefault(Channel.IDENTIFIER, List.of()),
                retrievalCounts, retrievalLimits);
    }

    /** NOT_APPLICABLE without invocations; otherwise the usage of the last invocation. */
    private UsageRecord usageOf(CallKind kind) {
        List<Invocation> list = invocations.get(kind);
        return list.isEmpty() ? UsageRecord.notApplicable() : list.get(list.size() - 1).usage;
    }

    /** Largest input-token bound of this kind's invocations; null when none happened. */
    private Long boundOf(CallKind kind) {
        return invocations.get(kind).stream().map(i -> i.inputTokenUpperBound).max(Long::compare).orElse(null);
    }

    /** Immutable copy of a trace. Contains no text from questions, prompts, code or answers. */
    public record TraceSnapshot(
            Map<Stage, Long> stageMs,
            Map<StreamMark, Long> streamMarkMs,
            Long totalMs,
            List<CandidateRef> rankedCandidates,
            List<CandidateRef> sentExcerpts,
            UsageRecord embeddingUsage,
            UsageRecord chatUsage,
            int embeddingLogicalCalls,
            int chatLogicalCalls,
            Long embeddingInputTokenBound,
            Long chatInputTokenBound,
            String responseModel,
            String embeddingModel,
            String gateReason,
            String grounding,
            String failureCode,
            Outcome outcome,
            int accountingAnomalies,
            // Diagnostics (null / empty in the eval harness):
            String traceId,
            Endpoint endpoint,
            Long repoId,
            String indexedCommit,
            /* vector channel before fusion; score = cosine distance */
            List<CandidateRef> vectorCandidates,
            /* keyword channel before fusion; score = ts_rank_cd */
            List<CandidateRef> keywordCandidates,
            /* identifier channel before fusion; score = match rank (1, 2 or 3) */
            List<CandidateRef> identifierCandidates,
            RetrievalCounts retrievalCounts,
            RetrievalLimits retrievalLimits
    ) {
    }

    /** Candidate counts per channel; bestDistance is the lowest vector distance or null. */
    public record RetrievalCounts(int vectorHits, int keywordHits, int identifierHits, Double bestDistance) {
    }

    /** Retrieval limits in force for the request. */
    public record RetrievalLimits(int vectorTopK, int keywordTopK, int finalTopK, double maxDistance) {
    }
}
