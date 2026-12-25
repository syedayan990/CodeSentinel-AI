package in.CodeSentinel.CodeSentinel_AI.optimize;

/**
 * The user has spent their daily token budget ({@code app.budget.daily-tokens-per-user}).
 * Rendered by GlobalExceptionHandler as 429 with Retry-After = seconds until the next UTC day.
 *
 * <p>Kept for the optimize package; it IS the budget package's exception (same code, message and handling), so
 * every handler of {@link in.CodeSentinel.CodeSentinel_AI.budget.DailyBudgetExceededException} also handles it.
 */
public class DailyBudgetExceededException extends in.CodeSentinel.CodeSentinel_AI.budget.DailyBudgetExceededException {

    public static final String CODE = in.CodeSentinel.CodeSentinel_AI.budget.DailyBudgetExceededException.CODE;

    public DailyBudgetExceededException(long retryAfterSeconds) {
        super(retryAfterSeconds);
    }
}
