package in.CodeSentinel.CodeSentinel_AI.budget;

import java.time.LocalDate;
import java.util.Objects;

/**
 * Shared per-user daily token budget (Part 10 Stage 2). Every billable model call is wrapped as
 * {@code reserve -> call -> settle}:
 *
 * <ol>
 *   <li><b>reserve</b> BEFORE the call: atomically, if {@code used + estimate <= limit}, the estimate is ADDED to
 *       the user's day total and a reservation record with a unique id is stored. Otherwise nothing changes and
 *       {@link DailyBudgetExceededException} (429) is thrown. There is no check-first/charge-later window: the
 *       check and the charge are one Redis script, shared by every application instance.</li>
 *   <li><b>settle</b> AFTER the call (success, failure or cancellation), exactly once per reservation id: the day
 *       total is adjusted by {@code charged - reserved} (a refund when the provider reported less, an extra charge
 *       when it reported more). Unknown usage settles at the full reservation. A second settlement of the same id
 *       changes nothing.</li>
 * </ol>
 *
 * <p><b>Crashes.</b> A reservation is charged from the moment it is made. If the process dies before settling,
 * the reservation simply stays charged in full (pessimistic, never lost, never charged twice). Reservation
 * records expire with the day total (2 days); an expired, never-settled reservation is final at its reserved
 * amount. Settlements that fail because Redis is briefly unavailable are retried (idempotently) by the next
 * ledger operation on the same instance.
 *
 * <p><b>Redis failure policy: fail closed.</b> When the shared store cannot be reached, {@link #reserve} and
 * {@link #requireAvailable} throw {@link BudgetUnavailableException} (503) and the model is not called. There is
 * no per-instance fallback counter.
 *
 * <p><b>Day window.</b> UTC calendar day: the budget resets at 00:00:00 UTC. A reservation is settled against
 * the day it was made on, even when it is settled after midnight.
 *
 * <p><b>Scope.</b> Counted: RAG chat completions (blocking and streaming), RAG question embeddings, agent review
 * calls and action-drafting calls. Explicitly NOT counted here: repository-indexing embeddings ({@code ChunkEmbedder}),
 * which are bounded by {@code app.indexing.*} (files and bytes per index) and, since Phase J, by their OWN per-user
 * daily budget ({@code IndexingBudget}, {@code app.budget.daily-index-tokens-per-user}, separate Redis keys) - never
 * by this chat budget; and the opt-in operator startup check {@code OpenAiEmbeddingSmokeTest} (one fixed sentence, off by
 * default, no user). {@code BudgetWiringTest} pins this list: a new model call site fails it until it is metered.
 */
public interface DailyTokenLedger {

    /** One reservation. {@code id} is unique; {@code tokens} is what was charged at reservation time. */
    record Reservation(String id, long userId, LocalDate day, long tokens) {

        /** The reservation of a disabled ledger: settling it does nothing. */
        public static final Reservation NONE = new Reservation("none", 0, LocalDate.EPOCH, 0);

        public Reservation {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(day, "day");
            if (tokens < 0) {
                throw new IllegalArgumentException("tokens must not be negative");
            }
        }
    }

    /** False when the budget is switched off ({@code app.budget.enabled=false}). */
    boolean enabled();

    /**
     * Reserves (and charges) {@code tokens} for one model call of {@code userId}.
     *
     * @throws DailyBudgetExceededException when today's remaining budget is smaller than {@code tokens}
     * @throws BudgetUnavailableException   when the shared store cannot account for the call
     */
    Reservation reserve(long userId, long tokens, String purpose);

    /**
     * Settles a reservation at {@code chargedTokens} (the provider-reported total, or the reserved amount when
     * usage is unknown). Idempotent per reservation id. Never throws: if the store is unavailable the reservation
     * stays charged in full and the settlement is retried later.
     */
    void settle(Reservation reservation, long chargedTokens);

    /** Settles at the full reserved amount: usage unknown (pessimistic). */
    default void settleUnknown(Reservation reservation) {
        settle(reservation, reservation.tokens());
    }

    /**
     * Refuses early (before queueing work) when nothing is left today. This is NOT the enforcement: every model
     * call still reserves; this only avoids starting work that cannot make a single call.
     *
     * @throws DailyBudgetExceededException when today's budget is used up
     * @throws BudgetUnavailableException   when the shared store cannot be read
     */
    void requireAvailable(long userId);

    /** A ledger that accounts nothing (budget switched off, or unit tests that do not exercise it). */
    DailyTokenLedger DISABLED = new DailyTokenLedger() {
        @Override
        public boolean enabled() {
            return false;
        }

        @Override
        public Reservation reserve(long userId, long tokens, String purpose) {
            return Reservation.NONE;
        }

        @Override
        public void settle(Reservation reservation, long chargedTokens) {
        }

        @Override
        public void requireAvailable(long userId) {
        }
    };
}
