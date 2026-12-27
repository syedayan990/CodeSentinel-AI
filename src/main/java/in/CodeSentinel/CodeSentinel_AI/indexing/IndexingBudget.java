package in.CodeSentinel.CodeSentinel_AI.indexing;

import in.CodeSentinel.CodeSentinel_AI.budget.BudgetProperties;
import in.CodeSentinel.CodeSentinel_AI.budget.DailyBudgetExceededException;
import in.CodeSentinel.CodeSentinel_AI.budget.DailyTokenLedger;
import in.CodeSentinel.CodeSentinel_AI.budget.RedisDailyTokenLedger;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

/**
 * Phase J: per-user DAILY budget for repository-indexing embeddings, separate from the chat budget (different Redis
 * keys {@code codesentinel:index-budget:...}, different limit {@code app.budget.daily-index-tokens-per-user}, same
 * {@code app.budget.enabled} switch). It reuses {@link RedisDailyTokenLedger} (atomic reserve -> settle, UTC day,
 * FAIL CLOSED when Redis is unavailable: {@code BudgetUnavailableException}, no embedding call).
 *
 * <p>Deliberately NOT a {@link DailyTokenLedger} bean, so it can never be injected where the chat ledger is meant.
 * Only counts, ids and amounts are logged by the ledger; never content.
 */
@Component
public class IndexingBudget {

    public static final String PREFIX = "codesentinel:index-budget:";
    static final String PURPOSE = "indexing";

    private final DailyTokenLedger ledger;

    @Autowired
    public IndexingBudget(StringRedisTemplate redis, BudgetProperties props) {
        this(props.enabled()
                ? new RedisDailyTokenLedger(RedisDailyTokenLedger.store(redis), props.dailyIndexTokensPerUser(),
                Clock.systemUTC(), PREFIX, Duration.ofDays(2))
                : DailyTokenLedger.DISABLED);
    }

    /** Tests: any ledger (an in-memory store, or DISABLED). */
    public IndexingBudget(DailyTokenLedger ledger) {
        this.ledger = ledger;
    }

    /** A budget that accounts nothing (tests and callers without a user). */
    public static IndexingBudget disabled() {
        return new IndexingBudget(DailyTokenLedger.DISABLED);
    }

    /**
     * Reserves (and charges) {@code tokens} for one job's embeddings before any embedding call.
     *
     * @throws IndexBudgetExceededException when today's remaining indexing budget is smaller
     * @throws in.CodeSentinel.CodeSentinel_AI.budget.BudgetUnavailableException when Redis cannot account for it
     */
    public DailyTokenLedger.Reservation reserve(long userId, long tokens) {
        try {
            return ledger.reserve(userId, Math.max(1, tokens), PURPOSE);
        } catch (DailyBudgetExceededException e) {
            throw new IndexBudgetExceededException(e.getRetryAfterSeconds());
        }
    }

    /** Settles at the charged amount (provider usage, else the estimate). Never throws. */
    public void settle(DailyTokenLedger.Reservation reservation, long chargedTokens) {
        if (reservation != null) {
            ledger.settle(reservation, Math.max(0, chargedTokens));
        }
    }

    /** Refuses early (before queueing a job) when nothing is left today. */
    public void requireAvailable(long userId) {
        try {
            ledger.requireAvailable(userId);
        } catch (DailyBudgetExceededException e) {
            throw new IndexBudgetExceededException(e.getRetryAfterSeconds());
        }
    }
}
