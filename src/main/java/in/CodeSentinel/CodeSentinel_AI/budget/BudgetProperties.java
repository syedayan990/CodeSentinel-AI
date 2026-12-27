package in.CodeSentinel.CodeSentinel_AI.budget;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Daily token budget ({@code app.budget.*}), Part 10 Stage 2.
 *
 * <p>{@code enabled} (default true) and {@code dailyTokensPerUser} (default 600,000; at least 8,000 so one agent
 * run at the minimum run budget fits). Registered through ConfigurationPropertiesScan; invalid values fail startup.
 *
 * <p>Phase J: {@code dailyIndexTokensPerUser} (default 2,000,000) is a SEPARATE per-user daily budget for
 * repository-indexing embeddings ({@code IndexingBudget}); it never draws on {@code dailyTokensPerUser}.
 */
@ConfigurationProperties(prefix = "app.budget")
public record BudgetProperties(Boolean enabled, Long dailyTokensPerUser, Long dailyIndexTokensPerUser) {

    /** Phase J: default daily indexing-embedding budget per user. */
    public static final long DEFAULT_DAILY_INDEX_TOKENS = 2_000_000;
    public static final long MIN_DAILY_INDEX_TOKENS = 1_000;

    /** Without the Phase J indexing budget (tests and older callers): its default. */
    public BudgetProperties(Boolean enabled, Long dailyTokensPerUser) {
        this(enabled, dailyTokensPerUser, null);
    }

    public static final long MIN_DAILY_TOKENS = 8_000;

    /** Default daily limit (answer-policy fix: larger context and output cap per answer; was 200,000). */
    public static final long DEFAULT_DAILY_TOKENS = 600_000;

    @ConstructorBinding
    public BudgetProperties {
        enabled = enabled == null || enabled;
        dailyTokensPerUser = dailyTokensPerUser == null ? DEFAULT_DAILY_TOKENS : dailyTokensPerUser;
        if (dailyTokensPerUser < MIN_DAILY_TOKENS) {
            throw new IllegalArgumentException(
                    "app.budget.daily-tokens-per-user must be at least " + MIN_DAILY_TOKENS + ".");
        }
        dailyIndexTokensPerUser = dailyIndexTokensPerUser == null ? DEFAULT_DAILY_INDEX_TOKENS : dailyIndexTokensPerUser;
        if (dailyIndexTokensPerUser < MIN_DAILY_INDEX_TOKENS) {
            throw new IllegalArgumentException(
                    "app.budget.daily-index-tokens-per-user must be at least " + MIN_DAILY_INDEX_TOKENS + ".");
        }
    }

    public static BudgetProperties defaults() {
        return new BudgetProperties(null, null);
    }
}
