package in.CodeSentinel.CodeSentinel_AI.budget;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Daily token budget ({@code app.budget.*}), Part 10 Stage 2.
 *
 * <p>{@code enabled} (default true) and {@code dailyTokensPerUser} (default 600,000; at least 8,000 so one agent
 * run at the minimum run budget fits). Registered through ConfigurationPropertiesScan; invalid values fail startup.
 */
@ConfigurationProperties(prefix = "app.budget")
public record BudgetProperties(Boolean enabled, Long dailyTokensPerUser) {

    public static final long MIN_DAILY_TOKENS = 8_000;

    /** Default daily limit (answer-policy fix: larger context and output cap per answer; was 200,000). */
    public static final long DEFAULT_DAILY_TOKENS = 600_000;

    public BudgetProperties {
        enabled = enabled == null || enabled;
        dailyTokensPerUser = dailyTokensPerUser == null ? DEFAULT_DAILY_TOKENS : dailyTokensPerUser;
        if (dailyTokensPerUser < MIN_DAILY_TOKENS) {
            throw new IllegalArgumentException(
                    "app.budget.daily-tokens-per-user must be at least " + MIN_DAILY_TOKENS + ".");
        }
    }

    public static BudgetProperties defaults() {
        return new BudgetProperties(null, null);
    }
}
