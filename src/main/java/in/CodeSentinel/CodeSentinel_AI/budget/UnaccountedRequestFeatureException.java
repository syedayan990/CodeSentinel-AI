package in.CodeSentinel.CodeSentinel_AI.budget;

import java.util.List;

/**
 * Part 10 Stage E.2: a model request carries something billable that the daily reservation does not count (for
 * example {@code n > 1}, media, a response format, an extra request body, or replayed reasoning). The request is
 * refused BEFORE any reservation or provider call.
 *
 * <p>It is a {@link BudgetUnavailableException}, so every existing fail-closed path (RAG chat and stream, agent review,
 * action drafting) handles it unchanged and the client sees the same safe 503 {@code TOKEN_BUDGET_UNAVAILABLE}: the
 * call could not be accounted, so it was not made. The feature names are for logs and tests only; they never carry
 * request content.
 */
public class UnaccountedRequestFeatureException extends BudgetUnavailableException {

    private final String path;
    private final List<String> features;

    public UnaccountedRequestFeatureException(String path, List<String> features) {
        this.path = path;
        this.features = List.copyOf(features);
    }

    /** Which call path refused the request (chat, chat-stream, agent-review, action-draft). */
    public String path() {
        return path;
    }

    /** Short names of the uncounted features, e.g. {@code "n=2"} or {@code "messages[1].media"}. */
    public List<String> features() {
        return features;
    }
}
