package in.CodeSentinel.CodeSentinel_AI.rag.ratelimit;

import in.CodeSentinel.CodeSentinel_AI.common.RateLimitExceededException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Fixed-window, per-user rate limiter for the chat endpoint.
 *
 * <p>Counts live in Redis (shared by all app instances) under
 * {@code codesentinel:ratelimit:chat:<userId>:<windowIndex>}, incremented and
 * given a TTL atomically by a Lua script.
 *
 * <p>Every request is also counted in an in-process counter aligned to the same
 * window, and the limit is enforced on the larger of the Redis and local counts.
 * So if Redis is unreachable, misbehaves or flaps, the limiter does NOT fail
 * open: this instance still never admits more than the limit per user per
 * window, and a warning is logged while Redis is unavailable.
 *
 * <p>The caller must pass the authenticated user's id (the JWT subject), never
 * an id taken from the request body.
 */
@Component
public class ChatRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(ChatRateLimiter.class);

    static final String KEY_PREFIX = "codesentinel:ratelimit:chat:";

    /** INCR the window counter and make sure it expires; returns the new count. */
    static final RedisScript<Long> INCREMENT_WITH_TTL = new DefaultRedisScript<>("""
            local count = redis.call('INCR', KEYS[1])
            if redis.call('PTTL', KEYS[1]) < 0 then
                redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            return count
            """, Long.class);

    private static final long DEGRADED_LOG_INTERVAL_MS = 60_000;

    /** After a Redis failure, skip Redis this long (local counts still enforce the limit). */
    static final Duration DEFAULT_REDIS_COOLDOWN = Duration.ofSeconds(5);

    private final StringRedisTemplate redis;
    /** {@link #KEY_PREFIX} for chat; another prefix only through the Phase J constructor. */
    private final String keyPrefix;
    private final ChatRateLimitProperties props;
    private final Clock clock;
    private final long redisCooldownMs;
    private final AtomicLong redisRetryAtMs = new AtomicLong(Long.MIN_VALUE);

    private final Map<Long, LocalWindow> localWindows = new ConcurrentHashMap<>();
    private final AtomicLong lastPurgedWindow = new AtomicLong(Long.MIN_VALUE);
    private final AtomicBoolean degraded = new AtomicBoolean(false);
    private final AtomicLong lastDegradedLogMs = new AtomicLong(Long.MIN_VALUE / 2);

    @Autowired
    public ChatRateLimiter(StringRedisTemplate redis, ChatRateLimitProperties props) {
        this(redis, props, Clock.systemUTC());
    }

    ChatRateLimiter(StringRedisTemplate redis, ChatRateLimitProperties props, Clock clock) {
        this(redis, props, clock, DEFAULT_REDIS_COOLDOWN);
    }

    ChatRateLimiter(StringRedisTemplate redis, ChatRateLimitProperties props, Clock clock, Duration redisCooldown) {
        this(redis, props, clock, redisCooldown, KEY_PREFIX);
    }

    /**
     * Phase J: the same fixed-window limiter under another key prefix (the index endpoint uses
     * {@code codesentinel:ratelimit:index:}). The chat limiter is always built with {@link #KEY_PREFIX} by the
     * constructors above, so its keys, limits and behaviour are unchanged.
     */
    public ChatRateLimiter(StringRedisTemplate redis, ChatRateLimitProperties props, Clock clock,
                           Duration redisCooldown, String keyPrefix) {
        if (keyPrefix == null || keyPrefix.isBlank() || !keyPrefix.endsWith(":")) {
            throw new IllegalArgumentException("keyPrefix must be non-blank and end with ':'");
        }
        this.keyPrefix = keyPrefix;
        this.redis = redis;
        this.props = props;
        this.clock = clock;
        this.redisCooldownMs = redisCooldown.toMillis();
    }

    /**
     * Records one chat request for {@code userId}.
     *
     * @throws RateLimitExceededException if the user is over the limit for the current window
     */
    public void acquire(long userId) {

        long windowMs = props.window().toMillis();
        long now = clock.millis();
        long windowIndex = Math.floorDiv(now, windowMs);

        purgeExpiredOncePerWindow(windowIndex);

        // Every request is counted locally, whether or not Redis works, so this
        // instance never admits more than the limit even if Redis flaps.
        long localCount = incrementLocally(userId, windowIndex);
        long redisCount = incrementInRedis(userId, windowIndex, windowMs);

        // Stricter of the two: Redis covers all instances, local covers Redis gaps.
        long count = Math.max(localCount, redisCount);

        if (count > props.maxRequests()) {
            long windowEndMs = (windowIndex + 1) * windowMs;
            long retryAfterSeconds = Math.ceilDiv(windowEndMs - now, 1000L);
            throw new RateLimitExceededException(retryAfterSeconds);
        }
    }

    /** Returns the new count, or -1 if Redis could not be used. */
    private long incrementInRedis(long userId, long windowIndex, long windowMs) {

        // Circuit open: avoid paying the Redis timeout on every request during an outage.
        if (clock.millis() < redisRetryAtMs.get()) {
            return -1;
        }

        try {
            Long count = redis.execute(
                    INCREMENT_WITH_TTL,
                    List.of(keyPrefix + userId + ":" + windowIndex),
                    String.valueOf(windowMs)
            );

            if (count == null || count < 1) {
                throw new IllegalStateException("Rate limit script returned no count.");
            }

            // Local counters are deliberately kept: requests admitted during the
            // outage still count against this window.
            if (degraded.compareAndSet(true, false)) {
                log.info("Chat rate limiter: Redis available again; using shared limits.");
            }

            return count;

        } catch (RuntimeException e) {
            redisRetryAtMs.set(clock.millis() + redisCooldownMs);
            reportDegraded(e);
            return -1;
        }
    }

    /**
     * Drops counters from earlier windows. Runs at most once per window: only the
     * first request that observes a new window index wins the CAS and scans.
     * ConcurrentHashMap's values().removeIf removes an entry only if it still holds
     * the stale value, so a concurrent compute() for the new window is never lost.
     */
    private void purgeExpiredOncePerWindow(long windowIndex) {

        long last = lastPurgedWindow.get();

        if (windowIndex > last && lastPurgedWindow.compareAndSet(last, windowIndex)) {
            localWindows.values().removeIf(w -> w.windowIndex < windowIndex);
        }
    }

    /** Atomically increments this user's counter for the window (per-key atomic compute). */
    private long incrementLocally(long userId, long windowIndex) {

        LocalWindow window = localWindows.compute(userId, (id, current) ->
                current == null || current.windowIndex != windowIndex
                        ? new LocalWindow(windowIndex, 1)
                        : new LocalWindow(windowIndex, current.count + 1));

        return window.count;
    }

    private void reportDegraded(RuntimeException e) {

        long now = clock.millis();
        boolean firstFailure = degraded.compareAndSet(false, true);
        long last = lastDegradedLogMs.get();

        if (firstFailure || now - last >= DEGRADED_LOG_INTERVAL_MS) {
            lastDegradedLogMs.set(now);
            // Exception class only: driver messages can carry connection details.
            log.warn("Chat rate limiter: Redis unavailable ({}); enforcing limits "
                            + "with the local in-memory fallback.",
                    e.getClass().getSimpleName());
        }
    }

    /** Phase K: what is left of the current window (GET /api/me/usage). */
    public record Quota(long limit, long remaining, long resetsInSeconds) {
    }

    /**
     * Phase K: READ-ONLY view of the user's current window (one Redis GET, never an increment; the local count when
     * Redis cannot be read). Does not change what {@link #acquire} admits.
     */
    public Quota quota(long userId) {
        long windowMs = props.window().toMillis();
        long now = clock.millis();
        long windowIndex = Math.floorDiv(now, windowMs);
        long used = 0;
        LocalWindow local = localWindows.get(userId);
        if (local != null && local.windowIndex == windowIndex) {
            used = local.count;
        }
        try {
            String v = redis.opsForValue().get(keyPrefix + userId + ":" + windowIndex);
            if (v != null) {
                used = Math.max(used, Long.parseLong(v));
            }
        } catch (RuntimeException e) {
            // unreadable: the local count is the best answer
        }
        long resetsIn = Math.ceilDiv((windowIndex + 1) * windowMs - now, 1000L);
        return new Quota(props.maxRequests(), Math.max(0, props.maxRequests() - used), resetsIn);
    }

    static String key(long userId, long windowIndex) {
        return KEY_PREFIX + userId + ":" + windowIndex;
    }

    /** Test hook: number of per-user local counters currently held. */
    int localCounterCount() {
        return localWindows.size();
    }

    private record LocalWindow(long windowIndex, long count) {
    }
}
