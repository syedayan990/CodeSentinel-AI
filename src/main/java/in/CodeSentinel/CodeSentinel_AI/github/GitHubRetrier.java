package in.CodeSentinel.CodeSentinel_AI.github;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.ResourceAccessException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

/**
 * Phase J3: retries the GitHub calls of ONE indexing job (a {@link Session} per job).
 *
 * <ul>
 *   <li><b>Retried:</b> {@link GitHubRateLimitException} (429, or a rate-limit 403), {@link GitHubTransientException}
 *       (502/503/504) and connection errors / timeouts ({@link ResourceAccessException}).</li>
 *   <li><b>Never retried:</b> everything else, notably 401, 404 and a permission 403 (fail fast, same errors).</li>
 *   <li><b>Waits:</b> a rate limit waits exactly as GitHub says ({@code Retry-After}, else {@code X-RateLimit-Reset}),
 *       else exponential backoff (1 s, 2 s, 4 s ...) with jitter. A rate limit closes a per-job GATE: every worker
 *       of the job waits on it before its next request, so parallel fetches do not keep hitting GitHub.</li>
 *   <li><b>Caps:</b> a single wait longer than {@code max-wait}, or total waiting above {@code max-total}, fails the
 *       job at once with a safe reason ("GitHub rate limit reached, try again after HH:MM UTC.") instead of
 *       hanging; {@code max-attempts} tries per request.</li>
 * </ul>
 * The session is thread-safe (the gate and the wait budget are guarded by one lock). Logs carry status codes,
 * attempts and waits only; never a token, a URL with a token, or content.
 */
public class GitHubRetrier {

    private static final Logger log = LoggerFactory.getLogger(GitHubRetrier.class);

    static final Duration BASE_BACKOFF = Duration.ofSeconds(1);
    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC);

    /** Sleeps; tests pass a fake that only advances a fake clock. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(Duration d) throws InterruptedException;
    }

    private final Duration maxWait;
    private final Duration maxTotal;
    private final int maxAttempts;
    private final Clock clock;
    private final Sleeper sleeper;
    private final DoubleSupplier jitter;

    /** {@code app.indexing.github-retry.*}: max-wait, max-total, max-attempts. */
    public GitHubRetrier(Duration maxWait, Duration maxTotal, int maxAttempts) {
        this(maxWait, maxTotal, maxAttempts, Clock.systemUTC(), d -> Thread.sleep(d.toMillis()),
                () -> ThreadLocalRandom.current().nextDouble());
    }

    /** @param jitter values in [0, 1): a backoff is multiplied by {@code 0.5 + jitter / 2} */
    public GitHubRetrier(Duration maxWait, Duration maxTotal, int maxAttempts, Clock clock, Sleeper sleeper,
                         DoubleSupplier jitter) {
        this.maxWait = maxWait;
        this.maxTotal = maxTotal;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.clock = clock;
        this.sleeper = sleeper;
        this.jitter = jitter;
    }

    /** A new per-job session: its own gate and its own total-wait budget. */
    public Session session() {
        return new Session();
    }

    /** The retries of one job. Thread-safe: the job's fetch workers share it. */
    public final class Session {

        private final Object lock = new Object();
        /** Epoch millis until which every worker of this job waits (the rate-limit gate). */
        private long gateUntilMs;
        /** Total waiting charged to this job so far. */
        private long waitedMs;
        private int retries;

        /** Runs {@code call}, retrying as described on {@link GitHubRetrier}. */
        public <T> T call(Supplier<T> call) {
            for (int attempt = 1; ; attempt++) {
                awaitGate();
                try {
                    return call.get();
                } catch (GitHubRateLimitException e) {
                    Duration wait = rateLimitWait(e, attempt);
                    if (attempt >= maxAttempts) {
                        throw safeRateLimit(wait);
                    }
                    closeGate(wait);
                    log.info("GitHub rate limit (attempt {}): all fetches of this job pause {} ms", attempt,
                            wait.toMillis());
                } catch (GitHubTransientException | ResourceAccessException e) {
                    if (attempt >= maxAttempts) {
                        throw e;
                    }
                    Duration wait = backoff(attempt);
                    chargeOwnWait(wait, e);
                    log.info("GitHub transient error {} (attempt {}): retrying in {} ms", statusOf(e), attempt,
                            wait.toMillis());
                    sleep(wait);
                }
            }
        }

        /** Retries made so far (tests and logs). */
        public int retries() {
            synchronized (lock) {
                return retries;
            }
        }

        /** Total wait charged to this job, in milliseconds. */
        public long waitedMillis() {
            synchronized (lock) {
                return waitedMs;
            }
        }

        private void awaitGate() {
            while (true) {
                long remaining;
                synchronized (lock) {
                    remaining = gateUntilMs - clock.millis();
                }
                if (remaining <= 0) {
                    return;
                }
                sleep(Duration.ofMillis(remaining));
            }
        }

        /**
         * Extends the gate to now + wait. The job's wait budget is charged only for the part not already covered by
         * the gate, so four workers hitting the same limit count it once.
         */
        private void closeGate(Duration wait) {
            synchronized (lock) {
                long now = clock.millis();
                long until = now + wait.toMillis();
                long extra = until - Math.max(gateUntilMs, now);
                if (extra > 0 && waitedMs + extra > maxTotal.toMillis()) {
                    throw safeRateLimit(wait);
                }
                if (extra > 0) {
                    waitedMs += extra;
                    gateUntilMs = until;
                }
                retries++;
            }
        }

        private void chargeOwnWait(Duration wait, RuntimeException cause) {
            synchronized (lock) {
                if (waitedMs + wait.toMillis() > maxTotal.toMillis()) {
                    throw cause;
                }
                waitedMs += wait.toMillis();
                retries++;
            }
        }

        /** GitHub's wait (Retry-After, else the reset time), else backoff; over max-wait fails at once. */
        private Duration rateLimitWait(GitHubRateLimitException e, int attempt) {
            Duration wait;
            if (e.getRetryAfter() != null) {
                wait = e.getRetryAfter();
            } else if (e.getResetAt() != null) {
                wait = Duration.between(clock.instant(), e.getResetAt()).plusSeconds(1);
            } else {
                wait = backoff(attempt);
            }
            if (wait.isNegative() || wait.isZero()) {
                wait = Duration.ofSeconds(1);
            }
            if (wait.compareTo(maxWait) > 0) {
                throw safeRateLimit(wait);
            }
            return wait;
        }

        private Duration backoff(int attempt) {
            long base = BASE_BACKOFF.toMillis() << Math.min(attempt - 1, 20);
            long ms = Math.min(base, maxWait.toMillis());
            return Duration.ofMillis((long) (ms * (0.5 + jitter.getAsDouble() / 2)));
        }

        private ApiException safeRateLimit(Duration wait) {
            Instant at = clock.instant().plus(wait);
            log.warn("GitHub rate limit: required wait {} s exceeds the job's limits; failing the job", wait.toSeconds());
            return new ApiException(HttpStatus.TOO_MANY_REQUESTS, GitHubRateLimitException.CODE,
                    "GitHub rate limit reached, try again after " + HH_MM.format(at) + " UTC.");
        }

        private void sleep(Duration d) {
            try {
                sleeper.sleep(d);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Indexing interrupted", ie);
            }
        }

        private static String statusOf(RuntimeException e) {
            return e instanceof GitHubTransientException t ? String.valueOf(t.getStatusCode()) : "io";
        }
    }
}
