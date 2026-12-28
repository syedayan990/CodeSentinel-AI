package in.CodeSentinel.CodeSentinel_AI.indexing;

import in.CodeSentinel.CodeSentinel_AI.rag.ratelimit.ChatRateLimitProperties;
import in.CodeSentinel.CodeSentinel_AI.rag.ratelimit.ChatRateLimiter;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

/**
 * Phase J4: per-user limit of {@code POST /api/repos/{id}/index} ({@code app.rate-limit.index.max-requests} per
 * {@code app.rate-limit.index.window}, default 5 per hour). It is the chat limiter's fixed-window implementation
 * (Redis Lua counter + local fallback, never fails open) under its own keys {@value #KEY_PREFIX}; over the limit it
 * throws the same {@code RateLimitExceededException} (429 {@code RATE_LIMITED} + Retry-After) as chat.
 *
 * <p>Not a {@link ChatRateLimiter} bean, so it can never be injected where the chat limiter is meant.
 */
@Component
public class IndexRateLimiter {

    public static final String KEY_PREFIX = "codesentinel:ratelimit:index:";
    public static final int DEFAULT_MAX_REQUESTS = 5;
    public static final Duration DEFAULT_WINDOW = Duration.ofHours(1);

    private final ChatRateLimiter limiter;

    @Autowired
    public IndexRateLimiter(StringRedisTemplate redis, Environment env) {
        this(redis, properties(Binder.get(env)), Clock.systemUTC());
    }

    public IndexRateLimiter(StringRedisTemplate redis, ChatRateLimitProperties props, Clock clock) {
        this.limiter = new ChatRateLimiter(redis, props, clock, Duration.ofSeconds(5), KEY_PREFIX);
    }

    /** {@code app.rate-limit.index.*}; each key falls back to the index default (not the chat default). */
    static ChatRateLimitProperties properties(Binder binder) {
        int max = binder.bind("app.rate-limit.index.max-requests", Integer.class).orElse(DEFAULT_MAX_REQUESTS);
        Duration window = binder.bind("app.rate-limit.index.window", Duration.class).orElse(DEFAULT_WINDOW);
        return new ChatRateLimitProperties(max, window);
    }

    /**
     * Records one index request of {@code userId} (the JWT subject).
     *
     * @throws in.CodeSentinel.CodeSentinel_AI.common.RateLimitExceededException over the limit (429 + Retry-After)
     */
    public void acquire(long userId) {
        limiter.acquire(userId);
    }

    /** Phase K: read-only view of the current hourly window (GET /api/me/usage). */
    public ChatRateLimiter.Quota quota(long userId) {
        return limiter.quota(userId);
    }
}
