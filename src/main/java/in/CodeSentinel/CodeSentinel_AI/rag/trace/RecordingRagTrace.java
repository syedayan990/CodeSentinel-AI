package in.CodeSentinel.CodeSentinel_AI.rag.trace;

import in.CodeSentinel.CodeSentinel_AI.rag.trace.TraceTypes.CallKind;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.TraceTypes.Outcome;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.TraceTypes.Stage;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.TraceTypes.StreamMark;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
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

    private final LongSupplier nanoClock;
    private final PreCallListener listener;
    private final long startNanos;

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
        this.nanoClock = nanoClock;
        this.listener = listener;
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

    @Override public synchronized void rankedCandidates(List<CandidateRef> list) { ranked = List.copyOf(list); }

    @Override public synchronized void sentExcerpts(List<CandidateRef> list) { sent = List.copyOf(list); }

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
                responseModel, embeddingModel, gateReason, grounding, failureCode, outcome, accountingAnomalies);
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
            int accountingAnomalies
    ) {
    }
}
