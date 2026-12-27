package in.CodeSentinel.CodeSentinel_AI.github;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;

import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.time.Instant;

/**
 * Phase J: GitHub's 429, or a 403 that is a rate limit ({@code X-RateLimit-Remaining: 0} or {@code Retry-After}).
 * Same code and message as before ({@code GITHUB_RATE_LIMITED}); it additionally keeps GitHub's wait hint so
 * {@link GitHubRetrier} can wait exactly as told. Never carries a token or a response body.
 */
public class GitHubRateLimitException extends ApiException {

    public static final String CODE = "GITHUB_RATE_LIMITED";
    public static final String MESSAGE = "GitHub API rate limit reached. Please try again later.";

    /** {@code Retry-After} in seconds, or null. */
    private final Duration retryAfter;
    /** {@code X-RateLimit-Reset} (epoch seconds), or null. */
    private final Instant resetAt;

    public GitHubRateLimitException(Duration retryAfter, Instant resetAt) {
        super(HttpStatus.TOO_MANY_REQUESTS, CODE, MESSAGE);
        this.retryAfter = retryAfter;
        this.resetAt = resetAt;
    }

    public Duration getRetryAfter() {
        return retryAfter;
    }

    public Instant getResetAt() {
        return resetAt;
    }
}
