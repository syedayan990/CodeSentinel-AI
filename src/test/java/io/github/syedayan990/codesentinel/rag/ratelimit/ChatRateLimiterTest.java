package io.github.syedayan990.codesentinel.rag.ratelimit;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.syedayan990.codesentinel.common.RateLimitExceededException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongPredicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link ChatRateLimiter}. Redis is replaced by a Mockito stub whose
 * answer reproduces the Lua script's INCR semantics on an in-memory map; no real
 * Redis is contacted.
 */
@ExtendWith(MockitoExtension.class)
class ChatRateLimiterTest {

    private static final int LIMIT = 3;
    private static final Duration WINDOW = Duration.ofMinutes(1);
    /** 10 s into a one-minute window. */
    private static final Instant T0 = Instant.parse("2026-12-19T10:00:10Z");

    @Mock private StringRedisTemplate redis;

    private final Map<String, Long> fakeRedis = new HashMap<>();
    private final List<String> keysSeen = new ArrayList<>();
    private final List<String> ttlArgsSeen = new ArrayList<>();
    private MutableClock clock;
    private ChatRateLimiter limiter;

    private Logger limiterLogger;
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(T0);
        limiter = new ChatRateLimiter(redis, new ChatRateLimitProperties(LIMIT, WINDOW), clock);

        limiterLogger = (Logger) LoggerFactory.getLogger(ChatRateLimiter.class);
        logs = new ListAppender<>();
        logs.start();
        limiterLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        limiterLogger.detachAppender(logs);
    }

    @SuppressWarnings("unchecked")
    private void redisWorks() {
        lenient().when(redis.execute(any(RedisScript.class), anyList(), anyString()))
                .thenAnswer(inv -> {
                    List<String> keys = inv.getArgument(1);
                    keysSeen.add(keys.get(0));
                    ttlArgsSeen.add(inv.getArgument(2));
                    return fakeRedis.merge(keys.get(0), 1L, Long::sum);
                });
    }

    @SuppressWarnings("unchecked")
    private void redisFails(RuntimeException e) {
        when(redis.execute(any(RedisScript.class), anyList(), anyString())).thenThrow(e);
    }

    private void acquireTimes(long userId, int times) {
        for (int i = 0; i < times; i++) {
            limiter.acquire(userId);
        }
    }

    // ---- Redis path --------------------------------------------------------------

    @Test
    void allowsRequestsUpToTheLimit() {
        redisWorks();
        assertThatCode(() -> acquireTimes(42L, LIMIT)).doesNotThrowAnyException();
    }

    @Test
    void requestOverTheLimitIsRejectedWith429RateLimitedAndRetryAfter() {
        redisWorks();
        acquireTimes(42L, LIMIT);

        RateLimitExceededException ex =
                catchThrowableOfType(RateLimitExceededException.class, () -> limiter.acquire(42L));

        assertThat(ex).isNotNull();
        assertThat(ex.getStatus().value()).isEqualTo(429);
        assertThat(ex.getCode()).isEqualTo("RATE_LIMITED");
        // 10 s into a 60 s window -> 50 s until the window resets.
        assertThat(ex.getRetryAfterSeconds()).isEqualTo(50);
        assertThat(ex.getMessage()).doesNotContain("42");
    }

    @Test
    void limitsAreIsolatedBetweenUsers() {
        redisWorks();
        acquireTimes(42L, LIMIT);
        assertThatThrownBy(() -> limiter.acquire(42L)).isInstanceOf(RateLimitExceededException.class);

        // Another user is unaffected by user 42 exhausting their quota.
        assertThatCode(() -> acquireTimes(7L, LIMIT)).doesNotThrowAnyException();
        assertThatThrownBy(() -> limiter.acquire(7L)).isInstanceOf(RateLimitExceededException.class);

        assertThat(keysSeen).allMatch(k -> k.startsWith(ChatRateLimiter.KEY_PREFIX));
        assertThat(keysSeen.stream().filter(k -> k.contains(":42:"))).hasSize(LIMIT + 1);
        assertThat(keysSeen.stream().filter(k -> k.contains(":7:"))).hasSize(LIMIT + 1);
    }

    @Test
    void keyContainsUserIdAndWindowAndTtlIsTheWindowLength() {
        redisWorks();
        limiter.acquire(42L);

        long windowIndex = T0.toEpochMilli() / WINDOW.toMillis();
        assertThat(keysSeen).containsExactly("codesentinel:ratelimit:chat:42:" + windowIndex);
        assertThat(ttlArgsSeen).containsExactly(String.valueOf(WINDOW.toMillis()));
    }

    @Test
    void countResetsInTheNextWindow() {
        redisWorks();
        acquireTimes(42L, LIMIT);
        assertThatThrownBy(() -> limiter.acquire(42L)).isInstanceOf(RateLimitExceededException.class);

        clock.advance(Duration.ofSeconds(50));   // exactly the next window

        assertThatCode(() -> acquireTimes(42L, LIMIT)).doesNotThrowAnyException();
    }

    // ---- Redis failure: protection must stay on ----------------------------------

    @Test
    void redisOutageFallsBackToLocalLimitInsteadOfFailingOpen() {
        redisFails(new RedisConnectionFailureException("Unable to connect to localhost:6380"));

        assertThatCode(() -> acquireTimes(42L, LIMIT)).doesNotThrowAnyException();
        assertThatThrownBy(() -> limiter.acquire(42L))
                .isInstanceOf(RateLimitExceededException.class);
    }

    @Test
    void localFallbackIsAlsoIsolatedBetweenUsersAndResetsPerWindow() {
        redisFails(new RedisConnectionFailureException("down"));

        acquireTimes(42L, LIMIT);
        assertThatThrownBy(() -> limiter.acquire(42L)).isInstanceOf(RateLimitExceededException.class);
        assertThatCode(() -> acquireTimes(7L, LIMIT)).doesNotThrowAnyException();

        clock.advance(Duration.ofSeconds(50));
        assertThatCode(() -> acquireTimes(42L, LIMIT)).doesNotThrowAnyException();
    }

    @Test
    @SuppressWarnings("unchecked")
    void nullOrInvalidScriptResultIsTreatedAsFailureNotAsAllowed() {
        when(redis.execute(any(RedisScript.class), anyList(), anyString())).thenReturn(null);

        acquireTimes(42L, LIMIT);
        assertThatThrownBy(() -> limiter.acquire(42L)).isInstanceOf(RateLimitExceededException.class);
    }

    @Test
    void outageIsLoggedAsWarningWithoutTheDriverMessage() {
        redisFails(new RedisConnectionFailureException("SENSITIVE-DRIVER-DETAIL host:6380"));

        acquireTimes(42L, 2);

        List<ILoggingEvent> warnings = logs.list.stream()
                .filter(e -> e.getLevel() == Level.WARN).toList();
        assertThat(warnings).hasSize(1);   // throttled: one warning per outage interval
        assertThat(warnings.get(0).getFormattedMessage())
                .contains("RedisConnectionFailureException")
                .contains("local in-memory fallback")
                .doesNotContain("SENSITIVE-DRIVER-DETAIL");
        assertThat(warnings.get(0).getThrowableProxy()).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void recoveryReturnsToSharedRedisCounts() {
        when(redis.execute(any(RedisScript.class), anyList(), anyString()))
                .thenThrow(new RedisConnectionFailureException("down"))
                .thenReturn(1L);

        limiter.acquire(42L);   // local fallback
        clock.advance(Duration.ofSeconds(6));   // past the Redis cooldown, same window
        limiter.acquire(42L);   // Redis back: count 1

        assertThat(logs.list).anyMatch(e -> e.getLevel() == Level.INFO
                && e.getFormattedMessage().contains("Redis available again"));
    }

    // ---- M-1 regression: intermittent Redis failures must not raise the limit ----------

    /** INCR-semantics Redis double whose calls fail according to {@code fails}; thread-safe. */
    private static final class FlakyRedis extends StringRedisTemplate {

        final ConcurrentHashMap<String, AtomicLong> counts = new ConcurrentHashMap<>();
        final AtomicLong calls = new AtomicLong();
        volatile LongPredicate fails;

        FlakyRedis(LongPredicate fails) {
            this.fails = fails;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
            long n = calls.incrementAndGet();
            if (fails.test(n)) {
                throw new RedisConnectionFailureException("simulated");
            }
            return (T) Long.valueOf(counts.computeIfAbsent(keys.get(0), k -> new AtomicLong()).incrementAndGet());
        }
    }

    /** No Redis cooldown, so every request really alternates between Redis and failure. */
    private ChatRateLimiter limiterWith(StringRedisTemplate template) {
        return new ChatRateLimiter(template, new ChatRateLimitProperties(LIMIT, WINDOW), clock, Duration.ZERO);
    }

    private static int allowedOutOf(ChatRateLimiter l, long userId, int requests) {
        int ok = 0;
        for (int i = 0; i < requests; i++) {
            try {
                l.acquire(userId);
                ok++;
            } catch (RateLimitExceededException e) {
                // limited
            }
        }
        return ok;
    }

    @Test
    void fiftyPercentRedisFailuresStillEnforceTheLimit() {
        ChatRateLimiter l = limiterWith(new FlakyRedis(n -> n % 2 == 1));

        assertThat(allowedOutOf(l, 42L, 100)).isEqualTo(LIMIT);
    }

    @Test
    void ninetyPercentRedisFailuresStillEnforceTheLimit() {
        ChatRateLimiter l = limiterWith(new FlakyRedis(n -> n % 10 != 0));

        assertThat(allowedOutOf(l, 42L, 100)).isEqualTo(LIMIT);
    }

    @Test
    void outageFollowedByRecoveryInTheSameWindowKeepsCountingOutageRequests() {
        FlakyRedis flaky = new FlakyRedis(n -> true);
        ChatRateLimiter l = limiterWith(flaky);

        assertThat(allowedOutOf(l, 42L, 2)).isEqualTo(2);      // outage: local 1, 2

        flaky.fails = n -> false;                               // Redis recovers, same window
        assertThat(allowedOutOf(l, 42L, 5)).isEqualTo(1);      // local 3 allowed, then 4, 5... rejected

        // Redis only saw post-recovery requests, yet the user got exactly LIMIT in total.
        assertThat(flaky.counts.values().stream().mapToLong(AtomicLong::get).sum()).isEqualTo(5);
        assertThat(logs.list).anyMatch(e -> e.getLevel() == Level.INFO
                && e.getFormattedMessage().contains("Redis available again"));
    }

    @Test
    void concurrentRequestsDuringIntermittentFailuresCannotExceedTheLimit() throws Exception {
        ChatRateLimiter l = limiterWith(new FlakyRedis(n -> n % 2 == 1));
        int threads = 64;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        l.acquire(42L);
                        allowed.incrementAndGet();
                    } catch (RateLimitExceededException e) {
                        // limited
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        // Never more than the limit. Under a burst well above the limit the stricter-of-two
        // counters may admit slightly fewer (local and Redis increments interleave in
        // different orders), which is the safe direction.
        assertThat(allowed.get()).isBetween(1, LIMIT);
    }

    @Test
    void countersResetInTheNextWindowDuringIntermittentFailures() {
        ChatRateLimiter l = limiterWith(new FlakyRedis(n -> n % 2 == 1));

        assertThat(allowedOutOf(l, 42L, 10)).isEqualTo(LIMIT);

        clock.advance(Duration.ofSeconds(50));   // next window

        assertThat(allowedOutOf(l, 42L, 10)).isEqualTo(LIMIT);
    }

    @Test
    void retryAfterIsCorrectWhetherRedisSucceedsOrFails() {
        // 10 s into a 60 s window -> 50 s to reset, in both modes.
        ChatRateLimiter healthy = limiterWith(new FlakyRedis(n -> false));
        allowedOutOf(healthy, 42L, LIMIT);
        assertThat(catchThrowableOfType(RateLimitExceededException.class, () -> healthy.acquire(42L))
                .getRetryAfterSeconds()).isEqualTo(50);

        ChatRateLimiter down = limiterWith(new FlakyRedis(n -> true));
        allowedOutOf(down, 42L, LIMIT);
        clock.advance(Duration.ofMillis(20_500));   // 30.5 s into the window -> ceil(29.5) = 30
        assertThat(catchThrowableOfType(RateLimitExceededException.class, () -> down.acquire(42L))
                .getRetryAfterSeconds()).isEqualTo(30);
    }

    @Test
    void redisCountStillWinsWhenOtherInstancesHaveUsedTheQuota() {
        // Another instance already used the user's quota: Redis says 3 before our first request.
        FlakyRedis shared = new FlakyRedis(n -> false);
        long windowIndex = T0.toEpochMilli() / WINDOW.toMillis();
        shared.counts.put(ChatRateLimiter.key(42L, windowIndex), new AtomicLong(LIMIT));

        assertThat(allowedOutOf(limiterWith(shared), 42L, 3)).isZero();
    }

    @Test
    void expiredLocalCountersArePurgedOnTheFirstRequestOfANewWindow() {
        ChatRateLimiter l = limiterWith(new FlakyRedis(n -> true));
        for (long user = 1; user <= 100; user++) {
            l.acquire(user);
        }
        assertThat(l.localCounterCount()).isEqualTo(100);   // no scan within the same window

        clock.advance(Duration.ofSeconds(50));               // new window
        l.acquire(500L);

        assertThat(l.localCounterCount()).isEqualTo(1);
    }

    // ---- L3: Redis cooldown avoids paying the timeout on every request ---------------

    @Test
    void afterAFailureRedisIsSkippedDuringTheCooldownAndRetriedAfterIt() {
        FlakyRedis flaky = new FlakyRedis(n -> n == 1);   // only the first call fails
        ChatRateLimiter l = new ChatRateLimiter(flaky, new ChatRateLimitProperties(LIMIT, WINDOW), clock,
                Duration.ofSeconds(5));

        l.acquire(42L);                                   // Redis call #1 fails -> cooldown
        l.acquire(42L);
        l.acquire(42L);
        assertThat(flaky.calls.get()).isEqualTo(1);       // skipped during cooldown
        assertThatThrownBy(() -> l.acquire(42L))          // limit still enforced locally
                .isInstanceOf(RateLimitExceededException.class);

        clock.advance(Duration.ofSeconds(5));             // cooldown over, same window
        assertThatThrownBy(() -> l.acquire(42L)).isInstanceOf(RateLimitExceededException.class);
        assertThat(flaky.calls.get()).isEqualTo(2);       // Redis retried
    }

    // ---- configuration ---------------------------------------------------------------

    @Test
    void propertiesDefaultWhenUnsetAndRejectInvalidValues() {
        ChatRateLimitProperties defaults = new ChatRateLimitProperties(null, null);
        assertThat(defaults.maxRequests()).isEqualTo(ChatRateLimitProperties.DEFAULT_MAX_REQUESTS);
        assertThat(defaults.window()).isEqualTo(ChatRateLimitProperties.DEFAULT_WINDOW);

        // An explicit 0 is a misconfiguration, not "use the default" (review L6).
        assertThatThrownBy(() -> new ChatRateLimitProperties(0, WINDOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-requests");
        assertThatThrownBy(() -> new ChatRateLimitProperties(-1, WINDOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ChatRateLimitProperties(5, Duration.ofMillis(10)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static final class MutableClock extends Clock {

        private Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public long millis() {
            return now.toEpochMilli();
        }
    }
}
