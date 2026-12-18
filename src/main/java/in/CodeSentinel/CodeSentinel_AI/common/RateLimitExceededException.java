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
        super(
                HttpStatus.TOO_MANY_REQUESTS,
                CODE,
                "Too many requests. Please wait before trying again."
        );
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
