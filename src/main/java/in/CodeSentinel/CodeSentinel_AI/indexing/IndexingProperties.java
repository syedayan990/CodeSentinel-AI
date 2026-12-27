package in.CodeSentinel.CodeSentinel_AI.indexing;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.time.Duration;

/**
 * @param includeTests     index test sources ({@code src/test/**}, {@code **}{@code /test/**}) too; default false
 *                         (see {@link IndexableFiles})
 * @param fetchConcurrency Phase J: GitHub blob fetches in flight per job (default 4, 1..16)
 * @param githubRetry      Phase J: retry of rate-limited / transient GitHub responses (see {@link GitHubRetry})
 */
@ConfigurationProperties(prefix = "app.indexing")
public record IndexingProperties(
        String queueKey,
        int maxFiles,
        long maxFileBytes,
        int embedBatchSize,
        long debugDelayMs,
        boolean includeTests,
        Integer fetchConcurrency,
        GitHubRetry githubRetry
) {

    public static final int DEFAULT_FETCH_CONCURRENCY = 4;
    public static final int MAX_FETCH_CONCURRENCY = 16;

    /**
     * @param maxWait     longest single wait (Retry-After / rate-limit reset / backoff); a longer one fails the job
     * @param maxTotal    longest total waiting per job
     * @param maxAttempts tries per request, the first one included
     */
    public record GitHubRetry(Duration maxWait, Duration maxTotal, Integer maxAttempts) {

        public static final Duration DEFAULT_MAX_WAIT = Duration.ofSeconds(60);
        public static final Duration DEFAULT_MAX_TOTAL = Duration.ofMinutes(5);
        public static final int DEFAULT_MAX_ATTEMPTS = 5;

        public GitHubRetry {
            maxWait = maxWait == null ? DEFAULT_MAX_WAIT : maxWait;
            maxTotal = maxTotal == null ? DEFAULT_MAX_TOTAL : maxTotal;
            maxAttempts = maxAttempts == null ? DEFAULT_MAX_ATTEMPTS : maxAttempts;
            if (maxWait.isNegative() || maxTotal.isNegative() || maxAttempts < 1) {
                throw new IllegalArgumentException("app.indexing.github-retry values must be positive.");
            }
        }

        public static GitHubRetry defaults() {
            return new GitHubRetry(null, null, null);
        }
    }

    @ConstructorBinding
    public IndexingProperties {
        fetchConcurrency = fetchConcurrency == null ? DEFAULT_FETCH_CONCURRENCY : fetchConcurrency;
        if (fetchConcurrency < 1 || fetchConcurrency > MAX_FETCH_CONCURRENCY) {
            throw new IllegalArgumentException("app.indexing.fetch-concurrency must be between 1 and "
                    + MAX_FETCH_CONCURRENCY + ".");
        }
        githubRetry = githubRetry == null ? GitHubRetry.defaults() : githubRetry;
    }

    /** Without the Phase J settings (tests and older callers): defaults. */
    public IndexingProperties(String queueKey, int maxFiles, long maxFileBytes, int embedBatchSize, long debugDelayMs,
                              boolean includeTests) {
        this(queueKey, maxFiles, maxFileBytes, embedBatchSize, debugDelayMs, includeTests, null, null);
    }

    /** Without {@code include-tests} (tests and older callers): test sources are excluded. */
    public IndexingProperties(String queueKey, int maxFiles, long maxFileBytes, int embedBatchSize, long debugDelayMs) {
        this(queueKey, maxFiles, maxFileBytes, embedBatchSize, debugDelayMs, false);
    }
}
