package io.github.syedayan990.codesentinel.budget;

import io.github.syedayan990.codesentinel.common.RateLimitExceededException;

/**
 * The user's daily token budget ({@code app.budget.daily-tokens-per-user}) cannot cover the next model call.
 * Rendered by GlobalExceptionHandler as 429 {@code DAILY_TOKEN_BUDGET_EXCEEDED} with Retry-After = seconds until
 * the next UTC midnight, when the budget resets.
 */
public class DailyBudgetExceededException extends RateLimitExceededException {

    public static final String CODE = "DAILY_TOKEN_BUDGET_EXCEEDED";
    public static final String MESSAGE = "Your daily AI token budget is used up. It resets at 00:00 UTC.";

    public DailyBudgetExceededException(long retryAfterSeconds) {
        super(CODE, MESSAGE, retryAfterSeconds);
    }
}
