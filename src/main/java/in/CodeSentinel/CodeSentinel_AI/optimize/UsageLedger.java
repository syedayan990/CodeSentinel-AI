package in.CodeSentinel.CodeSentinel_AI.optimize;

import in.CodeSentinel.CodeSentinel_AI.budget.DailyTokenLedger;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * Per-user daily token budget as seen from the optimize package (Part 10).
 *
 * <p>This is NOT a second ledger: it has no counters and no Redis keys of its own. Every operation goes to the one
 * shared {@link DailyTokenLedger} bean ({@code budget.BudgetConfiguration}: {@code RedisDailyTokenLedger}, or
 * {@code DailyTokenLedger.DISABLED} with {@code app.budget.enabled=false}), so the budget package's guarantees hold
 * unchanged: atomic reserve-before-call, settle-once, and fail closed (503) when Redis is unavailable.
 */
@Component
public class UsageLedger {

    private final DailyTokenLedger ledger;

    public UsageLedger(DailyTokenLedger ledger) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
    }

    /** The shared ledger every call is delegated to. */
    public DailyTokenLedger ledger() {
        return ledger;
    }

    /** False when the budget is switched off ({@code app.budget.enabled=false}). */
    public boolean enabled() {
        return ledger.enabled();
    }

    /**
     * Refuses early when today's budget is used up (429 {@code DAILY_TOKEN_BUDGET_EXCEEDED}), or 503 when the shared
     * store cannot be read. Not the enforcement itself: every model call still reserves.
     */
    public void requireAvailable(long userId) {
        ledger.requireAvailable(userId);
    }

    /** Reserves (and charges) {@code tokens} before one model call; see {@link DailyTokenLedger#reserve}. */
    public DailyTokenLedger.Reservation reserve(long userId, long tokens, String purpose) {
        return ledger.reserve(userId, tokens, purpose);
    }

    /** Settles a reservation at the provider-reported total; idempotent per reservation. */
    public void settle(DailyTokenLedger.Reservation reservation, long chargedTokens) {
        ledger.settle(reservation, chargedTokens);
    }

    /** Settles at the full reservation (usage unknown: pessimistic). */
    public void settleUnknown(DailyTokenLedger.Reservation reservation) {
        ledger.settleUnknown(reservation);
    }
}
