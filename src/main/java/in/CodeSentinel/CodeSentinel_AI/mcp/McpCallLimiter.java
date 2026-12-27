package in.CodeSentinel.CodeSentinel_AI.mcp;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Part 12: in-memory, Redis-free per-user limit for MCP tool calls (all four tools combined): at most
 * {@value #CALLS_PER_WINDOW} ACCEPTED calls in any rolling {@value #WINDOW_SECONDS}-second window.
 *
 * <p>Strict sliding window (no burst allowance): each user keeps the timestamps of its last
 * {@value #CALLS_PER_WINDOW} accepted calls in a ring buffer. A call at time {@code now} is accepted only if fewer
 * than {@value #CALLS_PER_WINDOW} accepted calls lie in {@code (now - 60s, now]}; a rejected call is not recorded.
 * So call 61 inside the window is refused, and a slot frees exactly when the oldest accepted call is 60 seconds old.
 * Time is measured with a monotonic clock ({@link System#nanoTime()} by default; injectable for tests) and read while
 * holding the user's lock, so the stored timestamps are in order.
 *
 * <p>Memory is bounded: at most {@code maxTrackedUsers} users (each a fixed array of {@value #CALLS_PER_WINDOW}
 * longs). New users are admitted only under a lock, so the bound is strict; when it is reached even after a sweep, a
 * NEW user is refused (fail closed). A user with no accepted call in the last window holds no state that matters and
 * is removed by a sweep (at most every {@value #SWEEP_INTERVAL_SECONDS}s, or immediately when the map is full). A swept
 * window is marked retired under its own lock, so a concurrent caller that still holds it retries with a fresh one
 * (the retired window was empty, so no accepted call is forgotten). Thread-safe.
 */
@Component
public class McpCallLimiter {

    public static final int CALLS_PER_WINDOW = 60;
    public static final long WINDOW_SECONDS = 60;
    static final int DEFAULT_MAX_TRACKED_USERS = 10_000;
    static final long SWEEP_INTERVAL_SECONDS = 30;

    private static final long WINDOW_NANOS = TimeUnit.SECONDS.toNanos(WINDOW_SECONDS);
    private static final int MAX_ATTEMPTS = 3;

    /** The accepted-call timestamps of one user, oldest first. Guarded by its own monitor. */
    static final class Window {
        private final long[] at;
        private int head;
        private int size;
        private boolean retired;

        Window(int capacity) {
            this.at = new long[capacity];
        }

        /** Drops accepted calls that are {@code >= 60s} old, i.e. outside {@code (now - 60s, now]}. */
        void evict(long now) {
            while (size > 0 && now - at[head] >= WINDOW_NANOS) {
                head = (head + 1) % at.length;
                size--;
            }
        }

        /** Records a call if fewer than the capacity are in the window. */
        boolean tryRecord(long now) {
            if (size == at.length) {
                return false;
            }
            at[(head + size) % at.length] = now;
            size++;
            return true;
        }

        int size() {
            return size;
        }
    }

    private final Map<Long, Window> windows = new ConcurrentHashMap<>();
    private final Object admission = new Object();
    private final LongSupplier nanoClock;
    private final int capacity;
    private final int maxTrackedUsers;
    private final AtomicLong lastSweepNanos;

    public McpCallLimiter() {
        this(System::nanoTime, CALLS_PER_WINDOW, DEFAULT_MAX_TRACKED_USERS);
    }

    /** For tests: injectable monotonic clock (nanoseconds) and limits. */
    McpCallLimiter(LongSupplier nanoClock, int callsPerWindow, int maxTrackedUsers) {
        if (callsPerWindow < 1 || maxTrackedUsers < 1) {
            throw new IllegalArgumentException("limits must be positive");
        }
        this.nanoClock = nanoClock;
        this.capacity = callsPerWindow;
        this.maxTrackedUsers = maxTrackedUsers;
        this.lastSweepNanos = new AtomicLong(nanoClock.getAsLong());
    }

    /**
     * Accepts and records one call for the user, or refuses it.
     *
     * @return true when the call may proceed; false when the user already has {@value #CALLS_PER_WINDOW} accepted
     *         calls in the last {@value #WINDOW_SECONDS} seconds (or a new user cannot be tracked because the bounded
     *         map is full)
     */
    public boolean tryAcquire(long userId) {
        sweepIfDue(nanoClock.getAsLong());
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            Window w = windows.get(userId);
            if (w == null) {
                w = admit(userId);
                if (w == null) {
                    return false;   // bound reached: fail closed
                }
            }
            synchronized (w) {
                if (w.retired) {
                    continue;       // swept meanwhile (it was empty): use a fresh window
                }
                long now = nanoClock.getAsLong();
                w.evict(now);
                return w.tryRecord(now);
            }
        }
        return false;
    }

    /** The user's window, creating it if the strict bound allows; null when the map is full. */
    private Window admit(long userId) {
        synchronized (admission) {
            Window existing = windows.get(userId);
            if (existing != null) {
                return existing;
            }
            if (windows.size() >= maxTrackedUsers) {
                sweep(nanoClock.getAsLong());
                if (windows.size() >= maxTrackedUsers) {
                    return null;
                }
            }
            Window w = new Window(capacity);
            windows.put(userId, w);   // the only insertion point: the bound cannot be exceeded
            return w;
        }
    }

    private void sweepIfDue(long now) {
        long last = lastSweepNanos.get();
        if (now - last >= TimeUnit.SECONDS.toNanos(SWEEP_INTERVAL_SECONDS) && lastSweepNanos.compareAndSet(last, now)) {
            sweep(now);
        }
    }

    /** Removes users without any accepted call in the last window. */
    private void sweep(long now) {
        for (Map.Entry<Long, Window> e : windows.entrySet()) {
            Window w = e.getValue();
            synchronized (w) {
                w.evict(now);
                if (w.size() == 0 && !w.retired) {
                    w.retired = true;
                    windows.remove(e.getKey(), w);
                }
            }
        }
    }

    /** Users currently tracked (for tests). */
    int trackedUsers() {
        return windows.size();
    }
}
