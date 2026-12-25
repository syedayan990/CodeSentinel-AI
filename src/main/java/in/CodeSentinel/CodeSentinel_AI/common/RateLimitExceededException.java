package in.CodeSentinel.CodeSentinel_AI.common;

import org.springframework.http.HttpStatus;

/**
 * Thrown when a caller exceeds a request rate limit. Rendered as HTTP 429 with a
 * Retry-After header by {@link GlobalExceptionHandler}.
 */
public class RateLimitExceededException extends ApiException {

    public static final String CODE = "RATE_LIMITED";

    private final long retryAfterSeconds;

    public RateLimitExceededException(long retryAfterSeconds) {
        this(CODE, "Too many requests. Please wait before trying again.", retryAfterSeconds);
    }

    /** Other 429 limits (Part 10: the daily token budget) with their own code; same Retry-After handling. */
    protected RateLimitExceededException(String code, String message, long retryAfterSeconds) {
        super(HttpStatus.TOO_MANY_REQUESTS, code, message);
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
