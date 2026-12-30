package io.github.syedayan990.codesentinel.eval.answer.budget;

import io.github.syedayan990.codesentinel.eval.answer.checkpoint.CheckpointStore.EventType;
import io.github.syedayan990.codesentinel.eval.answer.json.MiniJson;
import io.github.syedayan990.codesentinel.eval.answer.pricing.CostCalculator;
import io.github.syedayan990.codesentinel.eval.answer.pricing.CostCalculator.CostResult;
import io.github.syedayan990.codesentinel.eval.answer.pricing.PricingSnapshot;
import io.github.syedayan990.codesentinel.eval.answer.report.RunResult;
import io.github.syedayan990.codesentinel.rag.trace.RecordingRagTrace.PreCallListener;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.CallKind;
import io.github.syedayan990.codesentinel.rag.trace.UsageRecord;
import io.github.syedayan990.codesentinel.rag.trace.UsageStatus;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Hard budget for a live evaluation: logical provider calls and a conservative estimated-USD
 * upper bound. Nothing unknown is ever priced as zero.
 *
 * <h2>Before any paid call</h2>
 * The guard refuses to exist unless both configured models have a price, every bound is
 * positive and one unit's worst case fits the whole budget. Before every unit
 * {@link #checkUnit()} requires room for the unit's static worst case, and
 * {@link #reserveUnit()} holds that amount until the unit is settled. During the unit,
 * {@link #listener(Reservation)} is called (through the trace) immediately before each provider
 * invocation and vetoes it, before anything is sent, if it would be a second invocation of the
 * same kind or if its exact input-token bound exceeds the static bound the reservation was
 * computed from.
 *
 * <h2>Worst case of one logical call</h2>
 * {@code attempts x (inputBound x uncachedInputPrice + maxOutput x outputPrice)}, where
 * attempts is the proven maximum of HTTP transmissions per logical call (SDK retries + 1, with
 * silent re-sends disabled by the eval HTTP guard), inputBound is the UTF-8 byte bound of the
 * exact prompt plus framing (see PromptBounds) and maxOutput is the enforced
 * max-completion-tokens. Cached-input prices are validated never to exceed uncached ones.
 *
 * <h2>Settling</h2>
 * A finished attempt is charged {@code actualCost + (attempts - 1) x perAttemptWorst} when
 * usage was REPORTED and the reported model is priced; otherwise {@code attempts x perAttemptWorst}.
 * Unknown attempt counts use the maximum. A reported model that is not in the snapshot stops
 * the run (it is never priced as the configured model). Reported usage above the bound,
 * attempts above the maximum, or an accounting anomaly also stop the run.
 *
 * <h2>Resume</h2>
 * {@link #restoreFrom} must be called exactly once, before any reservation, with the full
 * checkpoint history. Finished attempts are re-charged from their stored results with the
 * same rules; INTERRUPTED and dangling STARTED attempts are charged the unit worst case.
 */
public final class BudgetGuard {

    public record Limits(int maxLogicalCalls, BigDecimal maxEstimatedUsd) {
        public Limits {
            if (maxLogicalCalls < LOGICAL_CALLS_PER_UNIT) {
                throw new IllegalArgumentException("maxLogicalCalls must be >= " + LOGICAL_CALLS_PER_UNIT);
            }
            if (maxEstimatedUsd == null || maxEstimatedUsd.signum() <= 0) {
                throw new IllegalArgumentException("maxEstimatedUsd must be > 0");
            }
        }
    }

    public record CallBounds(String chatModel, long maxChatInputTokens, int maxChatOutputTokens,
                             String embeddingModel, long maxEmbeddingInputTokens,
                             int maxHttpAttemptsPerLogicalCall) {
        public CallBounds {
            if (chatModel == null || chatModel.isBlank() || embeddingModel == null || embeddingModel.isBlank()) {
                throw new IllegalArgumentException("model ids are required");
            }
            if (maxChatInputTokens < 1 || maxChatOutputTokens < 1 || maxEmbeddingInputTokens < 1
                    || maxHttpAttemptsPerLogicalCall < 1) {
                throw new IllegalArgumentException("all bounds must be >= 1");
            }
        }
    }

    public enum Decision {
        ALLOW, STOP_CALL_BUDGET, STOP_COST_BUDGET, STOP_BOUND_VIOLATED, STOP_UNPRICED_MODEL, STOP_ACCOUNTING_ANOMALY
    }

    /** Thrown by the pre-call listener to veto a provider invocation before it is sent. */
    public static final class BudgetRefusedException extends RuntimeException {
        public BudgetRefusedException(String message) {
            super(message);
        }
    }

    /** Budget held for one unit between {@link #reserveUnit()} and settling. */
    public static final class Reservation {
        private final Set<CallKind> invoked = new HashSet<>();
        private boolean closed;

        private Reservation() {
        }
    }

    /** A unit makes at most one embedding call and one chat call. */
    public static final int LOGICAL_CALLS_PER_UNIT = 2;

    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);
    private static final int SCALE = 10;

    private final Limits limits;
    private final CallBounds bounds;
    private final CostCalculator costs;
    private final PricingSnapshot.ModelPrice chatPrice;
    private final PricingSnapshot.ModelPrice embeddingPrice;
    private final BigDecimal worstCaseUnitUsd;

    private boolean restored;
    private boolean touched;
    private Reservation open;
    private int spentLogicalCalls;
    private BigDecimal spentUsdUpperBound = BigDecimal.ZERO.setScale(SCALE);
    private Decision stop;
    private String stopDetail;

    public BudgetGuard(Limits limits, CallBounds bounds, PricingSnapshot pricing) {
        this.limits = limits;
        this.bounds = bounds;
        this.costs = new CostCalculator(pricing);
        this.chatPrice = pricing.price(bounds.chatModel()).orElseThrow(() ->
                new IllegalStateException("Cannot bound cost: chat model '" + bounds.chatModel()
                        + "' has no price in snapshot " + pricing.snapshotId() + ". Live run refused."));
        this.embeddingPrice = pricing.price(bounds.embeddingModel()).orElseThrow(() ->
                new IllegalStateException("Cannot bound cost: embedding model '" + bounds.embeddingModel()
                        + "' has no price in snapshot " + pricing.snapshotId() + ". Live run refused."));
        this.worstCaseUnitUsd = callWorst(CallKind.CHAT, bounds.maxChatInputTokens(), null)
                .add(callWorst(CallKind.EMBEDDING, bounds.maxEmbeddingInputTokens(), null))
                .setScale(SCALE, RoundingMode.UP);
        if (worstCaseUnitUsd.compareTo(limits.maxEstimatedUsd()) > 0) {
            throw new IllegalStateException("A single unit's worst case (" + worstCaseUnitUsd.toPlainString()
                    + " USD) exceeds the whole budget. Live run refused.");
        }
    }

    // ------------------------------------------------------------------ worst cases

    /** Worst case of ONE HTTP attempt of a call with this input bound. */
    public BigDecimal attemptWorst(CallKind kind, long inputTokenBound) {
        if (kind == CallKind.CHAT) {
            return per(inputTokenBound, chatPrice.inputPerMillion())
                    .add(per(bounds.maxChatOutputTokens(), chatPrice.outputPerMillion()));
        }
        return per(inputTokenBound, embeddingPrice.inputPerMillion());
    }

    /** Worst case of one logical call: attempts (null = the proven maximum) x per-attempt worst. */
    private BigDecimal callWorst(CallKind kind, long inputTokenBound, Integer attempts) {
        int a = attempts == null ? bounds.maxHttpAttemptsPerLogicalCall() : Math.max(1, attempts);
        return attemptWorst(kind, inputTokenBound).multiply(BigDecimal.valueOf(a));
    }

    private static BigDecimal per(long tokens, BigDecimal pricePerMillion) {
        return BigDecimal.valueOf(tokens).multiply(pricePerMillion).divide(MILLION, MathContext.DECIMAL128);
    }

    public BigDecimal worstCaseUnitUsd() {
        return worstCaseUnitUsd;
    }

    public int spentLogicalCalls() {
        return spentLogicalCalls;
    }

    public BigDecimal spentUsdUpperBound() {
        return spentUsdUpperBound;
    }

    public Decision stopDecision() {
        return stop;
    }

    // ------------------------------------------------------------------ resume

    /** Rebuild spending from the whole checkpoint history. Exactly once, before any reservation. */
    public void restoreFrom(List<Map<String, Object>> events) {
        if (restored) {
            throw new IllegalStateException("Budget already restored; refusing to count history twice");
        }
        if (touched) {
            throw new IllegalStateException("Budget must be restored before any unit is reserved or charged");
        }
        restored = true;
        Set<String> open = new HashSet<>();
        for (Map<String, Object> e : events) {
            EventType type = EventType.valueOf((String) e.get("type"));
            if (type.runLevel()) {
                continue;
            }
            String key = e.get("questionId") + "|" + e.get("repetition") + "|" + e.get("mode") + "|" + e.get("attempt");
            switch (type) {
                case STARTED -> open.add(key);
                case COMPLETED, FAILED -> {
                    open.remove(key);
                    Map<String, Object> r = MiniJson.obj(e, "result");
                    if (r == null) {
                        chargeWorstUnit();
                    } else {
                        charge(RunResult.fromMap(r));
                    }
                }
                case INTERRUPTED -> {
                    open.remove(key);
                    chargeWorstUnit();
                }
                default -> throw new IllegalStateException("Unexpected event " + type);
            }
        }
        for (int i = 0; i < open.size(); i++) {
            chargeWorstUnit();   // dangling STARTED: may have been billed
        }
    }

    // ------------------------------------------------------------------ before a unit

    /** Must pass before every unit. */
    public Decision checkUnit() {
        if (!restored) {
            throw new IllegalStateException("restoreFrom(history) must be called first (use an empty list for a new run)");
        }
        if (stop != null) {
            return stop;
        }
        if (spentLogicalCalls + LOGICAL_CALLS_PER_UNIT > limits.maxLogicalCalls()) {
            return Decision.STOP_CALL_BUDGET;
        }
        if (spentUsdUpperBound.add(worstCaseUnitUsd).compareTo(limits.maxEstimatedUsd()) > 0) {
            return Decision.STOP_COST_BUDGET;
        }
        return Decision.ALLOW;
    }

    /** Holds the unit worst case until {@link #settle} or {@link #settleUnknown}. */
    public Reservation reserveUnit() {
        Decision d = checkUnit();
        if (d != Decision.ALLOW) {
            throw new BudgetRefusedException("Unit refused: " + d);
        }
        if (open != null) {
            throw new IllegalStateException("Previous unit not settled");
        }
        touched = true;
        open = new Reservation();
        return open;
    }

    /** Per-invocation veto, called by the trace immediately before each paid call. */
    public PreCallListener listener(Reservation r) {
        return (kind, inputTokenBound) -> {
            synchronized (this) {
                if (r.closed || r != open) {
                    throw new BudgetRefusedException("No open reservation for this unit");
                }
                if (!r.invoked.add(kind)) {
                    stopWith(Decision.STOP_ACCOUNTING_ANOMALY, "second " + kind + " invocation in one unit");
                    throw new BudgetRefusedException("Second " + kind + " invocation in one unit refused");
                }
                long staticBound = kind == CallKind.CHAT ? bounds.maxChatInputTokens() : bounds.maxEmbeddingInputTokens();
                if (inputTokenBound > staticBound) {
                    stopWith(Decision.STOP_BOUND_VIOLATED, kind + " input bound " + inputTokenBound + " > " + staticBound);
                    throw new BudgetRefusedException(kind + " input bound exceeds the reserved bound; call refused");
                }
            }
        };
    }

    // ------------------------------------------------------------------ settling

    public synchronized void settle(Reservation r, RunResult result) {
        close(r);
        charge(result);
    }

    /** The attempt's outcome is unknown (harness failure): charge the unit worst case. */
    public synchronized void settleUnknown(Reservation r) {
        close(r);
        chargeWorstUnit();
    }

    private void close(Reservation r) {
        if (r == null || r != open || r.closed) {
            throw new IllegalStateException("Reservation is not the open one");
        }
        r.closed = true;
        open = null;
    }

    private void chargeWorstUnit() {
        touched = true;
        spentLogicalCalls += LOGICAL_CALLS_PER_UNIT;
        spentUsdUpperBound = spentUsdUpperBound.add(worstCaseUnitUsd);
    }

    /** Conservative charge of one finished attempt; also raises stop decisions. */
    private void charge(RunResult r) {
        touched = true;
        if (r.accountingAnomalies() > 0 || r.chatLogicalCalls() > 1 || r.embeddingLogicalCalls() > 1) {
            stopWith(Decision.STOP_ACCOUNTING_ANOMALY, "accounting anomaly in " + r.questionId());
        }
        spentLogicalCalls += r.chatLogicalCalls() + r.embeddingLogicalCalls();
        BigDecimal usd = callCharge(CallKind.CHAT, r.chatLogicalCalls(), r.chatUsage(), r.responseModel(),
                r.chatInputTokenBound() == null ? bounds.maxChatInputTokens() : r.chatInputTokenBound(),
                r.chatHttpAttempts())
                .add(callCharge(CallKind.EMBEDDING, r.embeddingLogicalCalls(), r.embeddingUsage(), r.embeddingModel(),
                        r.embeddingInputTokenBound() == null ? bounds.maxEmbeddingInputTokens() : r.embeddingInputTokenBound(),
                        r.embeddingHttpAttempts()));
        spentUsdUpperBound = spentUsdUpperBound.add(usd).setScale(SCALE, RoundingMode.UP);

        checkReported(r.chatUsage(), r.chatInputTokenBound(), bounds.maxChatOutputTokens(), "chat");
        checkReported(r.embeddingUsage(), r.embeddingInputTokenBound(), Integer.MAX_VALUE, "embedding");
        checkAttempts(r.chatHttpAttempts(), r.chatLogicalCalls());
        checkAttempts(r.embeddingHttpAttempts(), r.embeddingLogicalCalls());
    }

    private BigDecimal callCharge(CallKind kind, int calls, UsageRecord usage, String model, long bound, Integer attempts) {
        if (calls == 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal worst = callWorst(kind, bound, attempts).multiply(BigDecimal.valueOf(calls));
        if (usage == null || usage.status() != UsageStatus.REPORTED) {
            return worst;
        }
        CostResult c = costs.cost(kind, model, usage);
        if (model != null && "MODEL_UNPRICED".equals(c.unknownReason())) {
            // Never price an unexpected model as the configured one: keep the worst case and stop.
            stopWith(Decision.STOP_UNPRICED_MODEL, kind + " response model '" + model + "' is not in the pricing snapshot");
            return worst;
        }
        BigDecimal actual = c.known() ? c.usd() : c.upperBoundIfUncachedUsd();
        if (actual == null || calls != 1) {
            return worst;
        }
        int a = attempts == null ? bounds.maxHttpAttemptsPerLogicalCall() : Math.max(1, attempts);
        return actual.add(attemptWorst(kind, bound).multiply(BigDecimal.valueOf(a - 1L)));
    }

    private void checkReported(UsageRecord u, Long inputBound, int maxOut, String what) {
        if (u != null && u.status() == UsageStatus.REPORTED
                && ((inputBound != null && u.inputTokens() > inputBound) || u.outputTokens() > maxOut)) {
            stopWith(Decision.STOP_BOUND_VIOLATED, what + " usage exceeded its bound");
        }
    }

    private void checkAttempts(Integer attempts, int calls) {
        if (attempts != null && attempts > (long) bounds.maxHttpAttemptsPerLogicalCall() * Math.max(1, calls)) {
            stopWith(Decision.STOP_BOUND_VIOLATED, "HTTP attempts " + attempts + " exceed the proven maximum");
        }
    }

    private void stopWith(Decision d, String detail) {
        if (stop == null) {
            stop = d;
            stopDetail = detail;
        }
    }

    public Map<String, Object> summary() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("maxLogicalCalls", limits.maxLogicalCalls());
        m.put("maxEstimatedUsd", limits.maxEstimatedUsd());
        m.put("maxHttpAttemptsPerLogicalCall", bounds.maxHttpAttemptsPerLogicalCall());
        m.put("maxChatInputTokens", bounds.maxChatInputTokens());
        m.put("maxChatOutputTokens", bounds.maxChatOutputTokens());
        m.put("maxEmbeddingInputTokens", bounds.maxEmbeddingInputTokens());
        m.put("worstCaseUnitUsd", worstCaseUnitUsd);
        m.put("spentLogicalCallsIncludingRestored", spentLogicalCalls);
        m.put("spentUsdUpperBoundIncludingRestored", spentUsdUpperBound);
        m.put("stopDecision", stop == null ? null : stop.name());
        m.put("stopDetail", stopDetail);
        return m;
    }
}
