package in.CodeSentinel.CodeSentinel_AI.mcp;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Part 12: {@link McpCallLimiter}, a strict 60-calls-per-rolling-60-seconds window per user, with a controllable
 * monotonic clock. Pure unit test, no Spring, no Redis.
 */
class McpCallLimiterTest {

    private final AtomicLong now = new AtomicLong(1_000_000_000L);

    private McpCallLimiter limiter(int perWindow, int maxUsers) {
        return new McpCallLimiter(now::get, perWindow, maxUsers);
    }

    private void advanceMillis(long ms) {
        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(ms));
    }

    @Test
    void exactlySixtyCallsAreAcceptedAndTheSixtyFirstIsRejected() {
        McpCallLimiter l = limiter(McpCallLimiter.CALLS_PER_WINDOW, 100);
        for (int i = 0; i < 60; i++) {
            assertThat(l.tryAcquire(7L)).as("call %d", i + 1).isTrue();
        }
        assertThat(l.tryAcquire(7L)).as("call 61").isFalse();
    }

    @Test
    void thereIsNoBurstAfterIdleTimeOnlySixtyPerRollingWindow() {
        McpCallLimiter l = limiter(60, 100);
        advanceMillis(10 * 60_000);   // long idle: a token bucket would now allow a burst plus refill
        int accepted = 0;
        for (int second = 0; second < 60; second++) {   // 3 attempts per second for 60 seconds
            for (int k = 0; k < 3; k++) {
                accepted += l.tryAcquire(7L) ? 1 : 0;
            }
            advanceMillis(1_000);
        }
        // the 60 seconds just simulated form one rolling window ending at the last attempt
        assertThat(accepted).isEqualTo(60);
    }

    @Test
    void aCallBecomesEligibleExactlyWhenTheOldestAcceptedCallLeavesTheWindow() {
        McpCallLimiter l = limiter(60, 100);
        assertThat(l.tryAcquire(7L)).isTrue();          // t = 0
        advanceMillis(1_000);
        for (int i = 0; i < 59; i++) {
            assertThat(l.tryAcquire(7L)).isTrue();      // t = 1s, 59 more
        }
        assertThat(l.tryAcquire(7L)).isFalse();

        advanceMillis(58_999);                          // t = 59.999s: the first call is still inside
        assertThat(l.tryAcquire(7L)).isFalse();

        advanceMillis(1);                               // t = 60s: the first call left the window
        assertThat(l.tryAcquire(7L)).isTrue();
        assertThat(l.tryAcquire(7L)).isFalse();         // only one slot freed
    }

    @Test
    void rejectedCallsAreNotRecorded() {
        McpCallLimiter l = limiter(2, 100);
        assertThat(l.tryAcquire(7L)).isTrue();
        assertThat(l.tryAcquire(7L)).isTrue();
        for (int i = 0; i < 100; i++) {
            assertThat(l.tryAcquire(7L)).isFalse();     // these must not extend the window
        }
        advanceMillis(60_000);
        assertThat(l.tryAcquire(7L)).isTrue();
    }

    @Test
    void usersAreLimitedIndependently() {
        McpCallLimiter l = limiter(2, 100);
        assertThat(l.tryAcquire(1L)).isTrue();
        assertThat(l.tryAcquire(1L)).isTrue();
        assertThat(l.tryAcquire(1L)).isFalse();
        assertThat(l.tryAcquire(2L)).isTrue();
    }

    @Test
    void concurrentCallsNeverExceedTheMaximum() throws Exception {
        McpCallLimiter l = limiter(60, 100);
        int threads = 16;
        int perThread = 25;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                results.add(pool.submit(() -> {
                    start.await();
                    int granted = 0;
                    for (int i = 0; i < perThread; i++) {
                        granted += l.tryAcquire(7L) ? 1 : 0;
                    }
                    return granted;
                }));
            }
            start.countDown();
            int total = 0;
            for (Future<Integer> f : results) {
                total += f.get(10, TimeUnit.SECONDS);
            }
            assertThat(total).isEqualTo(60);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void theTrackedUserMapIsStrictlyBoundedAndFailsClosedWhenFull() {
        McpCallLimiter l = limiter(60, 3);
        assertThat(l.tryAcquire(1L)).isTrue();
        assertThat(l.tryAcquire(2L)).isTrue();
        assertThat(l.tryAcquire(3L)).isTrue();

        assertThat(l.tryAcquire(4L)).isFalse();      // full, nobody idle: refused and not tracked
        assertThat(l.trackedUsers()).isEqualTo(3);
        assertThat(l.tryAcquire(1L)).isTrue();       // known users keep working
    }

    @Test
    void theDefaultBoundIsTenThousandUsers() {
        McpCallLimiter l = limiter(60, McpCallLimiter.DEFAULT_MAX_TRACKED_USERS);
        for (long u = 1; u <= McpCallLimiter.DEFAULT_MAX_TRACKED_USERS; u++) {
            assertThat(l.tryAcquire(u)).isTrue();
        }
        assertThat(l.tryAcquire(10_001L)).isFalse();
        assertThat(l.trackedUsers()).isEqualTo(McpCallLimiter.DEFAULT_MAX_TRACKED_USERS);
    }

    @Test
    void idleUsersAreCleanedSoNewUsersCanBeTracked() {
        McpCallLimiter l = limiter(60, 2);
        l.tryAcquire(1L);
        l.tryAcquire(2L);

        advanceMillis(60_000);                       // no accepted call left in either window
        assertThat(l.tryAcquire(3L)).isTrue();
        assertThat(l.trackedUsers()).isLessThanOrEqualTo(2);
    }

    @Test
    void periodicSweepRemovesExpiredUsersButKeepsActiveOnes() {
        McpCallLimiter l = limiter(60, 100);
        for (long u = 1; u <= 10; u++) {
            l.tryAcquire(u);
        }
        advanceMillis(50_000);
        l.tryAcquire(5L);                            // user 5 active again (and a sweep at 50s removes no one)
        advanceMillis(40_000);                       // t = 90s: users 1-4, 6-10 idle for >= 60s, user 5 only 40s
        l.tryAcquire(99L);                           // triggers the next periodic sweep

        assertThat(l.trackedUsers()).isEqualTo(2);   // user 5 and user 99
    }

    @Test
    void invalidLimitsAreRejected() {
        assertThatThrownBy(() -> new McpCallLimiter(now::get, 0, 10)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new McpCallLimiter(now::get, 10, 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
