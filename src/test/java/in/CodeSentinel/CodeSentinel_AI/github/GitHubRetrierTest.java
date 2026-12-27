package in.CodeSentinel.CodeSentinel_AI.github;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.ResourceAccessException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase J3: retry rules of {@link GitHubRetrier} with a fake clock and a fake sleeper (nothing really sleeps).
 */
class GitHubRetrierTest {

    private static final Instant T0 = Instant.parse("2026-12-28T10:00:00Z");

    /** A clock that moves only when the fake sleeper says so. */
    static final class FakeClock extends Clock {
        final AtomicLong millis = new AtomicLong(T0.toEpochMilli());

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
            return Instant.ofEpochMilli(millis.get());
        }
    }

    private final FakeClock clock = new FakeClock();
    private final List<Duration> sleeps = Collections.synchronizedList(new ArrayList<>());

    /** Records the sleep and moves the clock forward by it. */
    private final GitHubRetrier.Sleeper advancing = d -> {
        sleeps.add(d);
        clock.millis.addAndGet(d.toMillis());
    };

    private GitHubRetrier retrier(GitHubRetrier.Sleeper sleeper) {
        return new GitHubRetrier(Duration.ofSeconds(60), Duration.ofMinutes(5), 5, clock, sleeper, () -> 0.0);
    }

    /** Throws the given failures in turn, then returns "ok"; counts invocations. */
    private static Supplier<String> failing(AtomicInteger calls, RuntimeException... failures) {
        return () -> {
            int n = calls.getAndIncrement();
            if (n < failures.length) {
                throw failures[n];
            }
            return "ok";
        };
    }

    private static GitHubRateLimitException retryAfter(long seconds) {
        return new GitHubRateLimitException(Duration.ofSeconds(seconds), null);
    }

    @Test
    void a429WithRetryAfterWaitsExactlyAsToldThenSucceeds() {
        AtomicInteger calls = new AtomicInteger();
        GitHubRetrier.Session s = retrier(advancing).session();

        assertThat(s.call(failing(calls, retryAfter(7)))).isEqualTo("ok");

        assertThat(calls.get()).isEqualTo(2);
        assertThat(sleeps).containsExactly(Duration.ofSeconds(7));
        assertThat(s.waitedMillis()).isEqualTo(7_000);
    }

    @Test
    void aRateLimitWithoutRetryAfterWaitsUntilTheResetTime() {
        AtomicInteger calls = new AtomicInteger();
        GitHubRetrier.Session s = retrier(advancing).session();

        s.call(failing(calls, new GitHubRateLimitException(null, T0.plusSeconds(20))));

        assertThat(sleeps).containsExactly(Duration.ofSeconds(21));     // reset + 1 s
    }

    @Test
    void transientErrorsAndConnectionErrorsBackOffExponentially() {
        AtomicInteger calls = new AtomicInteger();
        GitHubRetrier.Session s = retrier(advancing).session();

        assertThat(s.call(failing(calls, new GitHubTransientException(503), new GitHubTransientException(502),
                new ResourceAccessException("connection reset")))).isEqualTo("ok");

        // jitter 0 -> half of 1 s, 2 s, 4 s
        assertThat(sleeps).containsExactly(Duration.ofMillis(500), Duration.ofMillis(1000), Duration.ofMillis(2000));
        assertThat(s.retries()).isEqualTo(3);
    }

    @Test
    void unauthorizedNotFoundAndPermissionErrorsFailFastWithoutAnyRetry() {
        for (ApiException e : List.of(
                new ApiException(HttpStatus.UNAUTHORIZED, "GITHUB_REAUTH_REQUIRED", "GitHub rejected the stored token."),
                new ApiException(HttpStatus.NOT_FOUND, "GITHUB_NOT_FOUND", "Repository not found."),
                new ApiException(HttpStatus.FORBIDDEN, "GITHUB_FORBIDDEN", "GitHub denied access."))) {
            AtomicInteger calls = new AtomicInteger();
            GitHubRetrier.Session s = retrier(advancing).session();
            assertThatThrownBy(() -> s.call(failing(calls, e))).isSameAs(e);
            assertThat(calls.get()).as(e.getCode()).isEqualTo(1);
        }
        assertThat(sleeps).isEmpty();
    }

    @Test
    void aWaitLongerThanMaxWaitFailsAtOnceWithTheSafeTime() {
        AtomicInteger calls = new AtomicInteger();
        GitHubRetrier.Session s = retrier(advancing).session();

        assertThatThrownBy(() -> s.call(failing(calls, retryAfter(3600))))
                .isInstanceOf(ApiException.class)
                .hasMessage("GitHub rate limit reached, try again after 11:00 UTC.")
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("GITHUB_RATE_LIMITED");
        assertThat(calls.get()).isEqualTo(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void theJobsTotalWaitIsCapped() {
        GitHubRetrier r = new GitHubRetrier(Duration.ofSeconds(60), Duration.ofSeconds(50), 5, clock, advancing,
                () -> 0.0);
        GitHubRetrier.Session s = r.session();
        s.call(failing(new AtomicInteger(), retryAfter(30)));                 // 30 s of 50 s used

        assertThatThrownBy(() -> s.call(failing(new AtomicInteger(), retryAfter(30))))
                .isInstanceOf(ApiException.class)
                .hasMessageStartingWith("GitHub rate limit reached, try again after ");
        assertThat(s.waitedMillis()).isEqualTo(30_000);
    }

    @Test
    void attemptsAreCapped() {
        AtomicInteger calls = new AtomicInteger();
        GitHubRetrier r = new GitHubRetrier(Duration.ofSeconds(60), Duration.ofMinutes(5), 3, clock, advancing,
                () -> 0.0);
        GitHubTransientException last = new GitHubTransientException(504);
        assertThatThrownBy(() -> r.session().call(failing(calls, new GitHubTransientException(503),
                new GitHubTransientException(503), last))).isSameAs(last);
        assertThat(calls.get()).isEqualTo(3);
    }

    // ---------------------------------------------------------------- the shared gate (threads)

    /** A sleeper that records, then blocks until the test releases it (the test moves the clock). */
    private final CountDownLatch release = new CountDownLatch(1);
    private final GitHubRetrier.Sleeper blocking = d -> {
        sleeps.add(d);
        if (!release.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("never released");
        }
    };

    private static void awaitSleeps(List<Duration> sleeps, int n) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (sleeps.size() < n && System.nanoTime() < end) {
            Thread.sleep(5);
        }
        assertThat(sleeps).hasSize(n);
    }

    @Test
    void aRateLimitOnOneWorkerPausesEveryOtherWorkerOfTheJobOnTheGate() throws Exception {
        GitHubRetrier.Session s = retrier(blocking).session();
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger aCalls = new AtomicInteger();
        List<String> results = Collections.synchronizedList(new ArrayList<>());

        Thread a = Thread.ofVirtual().start(() -> results.add(s.call(() -> {
            requests.incrementAndGet();
            if (aCalls.getAndIncrement() == 0) {
                throw retryAfter(30);
            }
            return "a";
        })));
        awaitSleeps(sleeps, 1);                     // A hit the limit and waits on the gate

        Thread b = Thread.ofVirtual().start(() -> results.add(s.call(() -> {
            requests.incrementAndGet();
            return "b";
        })));
        awaitSleeps(sleeps, 2);                     // B waits on the same gate BEFORE sending anything
        assertThat(requests.get()).isEqualTo(1);
        assertThat(sleeps).allMatch(d -> d.compareTo(Duration.ofSeconds(29)) > 0);

        clock.millis.addAndGet(30_000);
        release.countDown();
        a.join(10_000);
        b.join(10_000);

        assertThat(results).containsExactlyInAnyOrder("a", "b");
        assertThat(requests.get()).isEqualTo(3);
        assertThat(s.waitedMillis()).isEqualTo(30_000);
    }

    @Test
    void workersHittingTheSameLimitAtOnceChargeTheWaitOnlyOnce() throws Exception {
        GitHubRetrier.Session s = retrier(blocking).session();
        CyclicBarrier together = new CyclicBarrier(4);
        List<Thread> workers = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            AtomicInteger calls = new AtomicInteger();
            workers.add(Thread.ofVirtual().start(() -> s.call(() -> {
                if (calls.getAndIncrement() == 0) {
                    try {
                        together.await(10, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    throw retryAfter(30);
                }
                return "ok";
            })));
        }
        awaitSleeps(sleeps, 4);
        assertThat(s.waitedMillis()).isEqualTo(30_000);     // one pause, not four
        assertThat(s.retries()).isEqualTo(4);

        clock.millis.addAndGet(30_000);
        release.countDown();
        for (Thread t : workers) {
            t.join(10_000);
            assertThat(t.isAlive()).isFalse();
        }
    }
}
