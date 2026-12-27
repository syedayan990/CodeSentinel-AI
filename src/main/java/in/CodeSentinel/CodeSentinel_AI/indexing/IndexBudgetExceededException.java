package in.CodeSentinel.CodeSentinel_AI.indexing;

import in.CodeSentinel.CodeSentinel_AI.common.RateLimitExceededException;

/**
 * Phase J: the user's daily indexing-embedding budget ({@code app.budget.daily-index-tokens-per-user}) cannot cover
 * the chunks a job still has to embed. 429 {@code INDEX_BUDGET_EXCEEDED} with Retry-After = seconds until 00:00 UTC
 * when thrown by the index endpoint; inside a job it becomes the job's safe failure reason and nothing is embedded.
 */
public class IndexBudgetExceededException extends RateLimitExceededException {

    public static final String CODE = "INDEX_BUDGET_EXCEEDED";
    public static final String MESSAGE = "Your daily indexing budget is used up. It resets at 00:00 UTC.";

    public IndexBudgetExceededException(long retryAfterSeconds) {
        super(CODE, MESSAGE, retryAfterSeconds);
    }
}
