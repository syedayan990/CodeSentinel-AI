package io.github.syedayan990.codesentinel.budget;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link DailyTokenLedger} on Redis, shared by every application instance (see the interface for the policy).
 *
 * <p>Keys (the {@code {u<id>}} hash tag keeps one user's keys in one cluster slot, so each script touches a
 * single slot):
 * <ul>
 *   <li>{@code <prefix>{u<userId>}:<yyyy-MM-dd>:used} - tokens charged that UTC day (reservations included);</li>
 *   <li>{@code <prefix>{u<userId>}:res:<id>} - hash {amount, state RESERVED|SETTLED, charged};</li>
 *   <li>{@code <prefix>{u<userId>}:<yyyy-MM-dd>:overage} - tokens billed above their reservations that day (an
 *       ERROR is logged for each; with the conservative reservations of {@link TokenEstimates} it should stay 0).</li>
 * </ul>
 * Reservations are conservative upper bounds, so the day total admits no call that could push actual usage past
 * the limit unless a provider bills more than the bound; such usage is still charged, and counted as overage.
 * Both expire after {@link #DEFAULT_TTL}. Nothing here reads or logs prompts, answers or credentials.
 */
public class RedisDailyTokenLedger implements DailyTokenLedger {

    private static final Logger log = LoggerFactory.getLogger(RedisDailyTokenLedger.class);

    public static final String DEFAULT_PREFIX = "codesentinel:budget:";
    static final Duration DEFAULT_TTL = Duration.ofDays(2);
    static final int MAX_PENDING_SETTLEMENTS = 10_000;
    private static final long WARN_INTERVAL_MS = 60_000;

    /**
     * KEYS[1] day total, KEYS[2] reservation; ARGV[1] amount, ARGV[2] limit, ARGV[3] ttl ms.
     * Returns {1, total} reserved | {0, total} refused (nothing changed) | {-2, 0} duplicate reservation id.
     */
    static final RedisScript<List> RESERVE = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[2]) == 1 then
                return {-2, 0}
            end
            local amount = tonumber(ARGV[1])
            local limit = tonumber(ARGV[2])
            local used = tonumber(redis.call('GET', KEYS[1]) or '0')
            if used + amount > limit then
                return {0, used}
            end
            used = redis.call('INCRBY', KEYS[1], amount)
            if redis.call('PTTL', KEYS[1]) < 0 then
                redis.call('PEXPIRE', KEYS[1], ARGV[3])
            end
            redis.call('HSET', KEYS[2], 'amount', amount, 'state', 'RESERVED')
            redis.call('PEXPIRE', KEYS[2], ARGV[3])
            return {1, used}
            """, List.class);

    /**
     * KEYS[1] reservation, KEYS[2] day total of the reservation's day, KEYS[3] overage counter of that day;
     * ARGV[1] charged, ARGV[2] ttl ms.
     * Returns {1, delta} settled within the reservation (delta <= 0: refund) | {2, delta} settled ABOVE the
     * reservation (actual usage charged in full AND the excess added to the overage counter) | {0, 0} already
     * settled (no change) | {-1, 0} unknown or expired (no change).
     * The real figure is always charged: an overage is recorded, never discarded or capped.
     */
    static final RedisScript<List> SETTLE = new DefaultRedisScript<>("""
            local state = redis.call('HGET', KEYS[1], 'state')
            if not state then
                return {-1, 0}
            end
            if state == 'SETTLED' then
                return {0, 0}
            end
            local amount = tonumber(redis.call('HGET', KEYS[1], 'amount'))
            local delta = tonumber(ARGV[1]) - amount
            if delta ~= 0 then
                redis.call('INCRBY', KEYS[2], delta)
                if redis.call('PTTL', KEYS[2]) < 0 then
                    redis.call('PEXPIRE', KEYS[2], ARGV[2])
                end
            end
            local status = 1
            if delta > 0 then
                redis.call('INCRBY', KEYS[3], delta)
                if redis.call('PTTL', KEYS[3]) < 0 then
                    redis.call('PEXPIRE', KEYS[3], ARGV[2])
                end
                status = 2
            end
            redis.call('HSET', KEYS[1], 'state', 'SETTLED', 'charged', ARGV[1])
            return {status, delta}
            """, List.class);

    /** The Redis operations the ledger needs; a seam so tests can inject outages around a real Redis. */
    public interface Store {
        List<Long> reserve(String usedKey, String reservationKey, long amount, long limit, long ttlMs);

        List<Long> settle(String reservationKey, String usedKey, String overageKey, long charged, long ttlMs);

        Long get(String key);
    }

    /** The production store: the scripts above on a {@link StringRedisTemplate}. */
    public static Store store(StringRedisTemplate redis) {
        Objects.requireNonNull(redis, "redis");
        return new Store() {
            @Override
            public List<Long> reserve(String usedKey, String reservationKey, long amount, long limit, long ttlMs) {
                return longs(redis.execute(RESERVE, List.of(usedKey, reservationKey),
                        String.valueOf(amount), String.valueOf(limit), String.valueOf(ttlMs)));
            }

            @Override
            public List<Long> settle(String reservationKey, String usedKey, String overageKey, long charged,
                                     long ttlMs) {
                return longs(redis.execute(SETTLE, List.of(reservationKey, usedKey, overageKey),
                        String.valueOf(charged), String.valueOf(ttlMs)));
            }

            @Override
            public Long get(String key) {
                String v = redis.opsForValue().get(key);
                return v == null ? null : Long.parseLong(v);
            }
        };
    }

    private record Pending(Reservation reservation, long charged) {
    }

    private final Store store;
    private final long dailyLimit;
    private final Clock clock;
    private final String prefix;
    private final Duration ttl;
    /** Settlements that could not reach Redis, retried (idempotently) by later operations. Insertion order. */
    private final Map<String, Pending> pending = new LinkedHashMap<>();
    private final AtomicLong lastWarnMs = new AtomicLong(Long.MIN_VALUE / 2);

    public RedisDailyTokenLedger(StringRedisTemplate redis, BudgetProperties props) {
        this(store(redis), props.dailyTokensPerUser(), Clock.systemUTC(), DEFAULT_PREFIX, DEFAULT_TTL);
    }

    public RedisDailyTokenLedger(Store store, long dailyLimit, Clock clock, String prefix, Duration ttl) {
        this.store = Objects.requireNonNull(store, "store");
        if (dailyLimit < 1) {
            throw new IllegalArgumentException("dailyLimit must be positive");
        }
        this.dailyLimit = dailyLimit;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.prefix = Objects.requireNonNull(prefix, "prefix");
        this.ttl = Objects.requireNonNull(ttl, "ttl");
    }

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public Reservation reserve(long userId, long tokens, String purpose) {
        requireUser(userId);
        if (tokens < 1) {
            throw new IllegalArgumentException("a reservation must be positive");
        }
        flushPending();
        LocalDate day = today();
        Reservation r = new Reservation(UUID.randomUUID().toString(), userId, day, tokens);
        List<Long> result;
        try {
            result = store.reserve(usedKey(userId, day), reservationKey(r), tokens, dailyLimit, ttl.toMillis());
        } catch (RuntimeException e) {
            warn("reserve", e);
            throw new BudgetUnavailableException();
        }
        long status = status(result);
        if (status == 1) {
            return r;
        }
        if (status == 0) {
            log.info("Daily token budget refused userId={} purpose={} requested={} usedToday={} limit={}",
                    userId, purpose, tokens, value(result), dailyLimit);
            throw new DailyBudgetExceededException(secondsUntilReset());
        }
        // a random UUID collided or the script misbehaved: never call the model unaccounted
        log.error("Daily token budget reservation rejected unexpectedly userId={} status={}", userId, status);
        throw new BudgetUnavailableException();
    }

    @Override
    public void settle(Reservation reservation, long chargedTokens) {
        if (reservation == null || reservation == Reservation.NONE) {
            return;
        }
        long charged = Math.max(0, chargedTokens);
        flushPending();
        if (!trySettle(reservation, charged)) {
            synchronized (pending) {
                if (pending.size() >= MAX_PENDING_SETTLEMENTS) {
                    // dropping keeps the oldest reservation charged in full: an overcharge, never an undercharge
                    Iterator<String> oldest = pending.keySet().iterator();
                    oldest.next();
                    oldest.remove();
                }
                pending.put(reservation.id(), new Pending(reservation, charged));
            }
        }
    }

    @Override
    public void requireAvailable(long userId) {
        requireUser(userId);
        flushPending();
        Long used;
        try {
            used = store.get(usedKey(userId, today()));
        } catch (RuntimeException e) {
            warn("read", e);
            throw new BudgetUnavailableException();
        }
        if (used != null && used >= dailyLimit) {
            throw new DailyBudgetExceededException(secondsUntilReset());
        }
    }

    /** Tokens charged to {@code userId} today (reservations included). */
    public long usedToday(long userId) {
        try {
            Long used = store.get(usedKey(userId, today()));
            return used == null ? 0 : used;
        } catch (RuntimeException e) {
            warn("read", e);
            throw new BudgetUnavailableException();
        }
    }

    /** Tokens billed today ABOVE their reservations (should stay 0; see TokenEstimates). */
    public long overageToday(long userId) {
        try {
            Long over = store.get(overageKey(userId, today()));
            return over == null ? 0 : over;
        } catch (RuntimeException e) {
            warn("read", e);
            throw new BudgetUnavailableException();
        }
    }

    /** Settlements waiting for Redis on this instance. */
    public int pendingSettlements() {
        synchronized (pending) {
            return pending.size();
        }
    }

    /** Retries waiting settlements; stops at the first failure (Redis still down). */
    void flushPending() {
        while (true) {
            Pending next;
            synchronized (pending) {
                if (pending.isEmpty()) {
                    return;
                }
                next = pending.values().iterator().next();
            }
            if (!trySettle(next.reservation(), next.charged())) {
                return;
            }
            synchronized (pending) {
                pending.remove(next.reservation().id());
            }
        }
    }

    private boolean trySettle(Reservation r, long charged) {
        try {
            List<Long> result = store.settle(reservationKey(r), usedKey(r.userId(), r.day()),
                    overageKey(r.userId(), r.day()), charged, ttl.toMillis());
            long status = status(result);
            if (status == -1) {
                // expired or never stored: the reservation stays charged at its reserved amount (final)
                log.warn("Token reservation {} was not found at settlement; it stays charged in full", r.id());
            } else if (status == 2) {
                // the provider billed more than the conservative upper bound: an assumption in TokenEstimates was
                // wrong. The real usage IS charged and the excess counted; ids and amounts only, never content.
                log.error("Daily token budget OVERAGE: provider usage exceeded its reservation userId={} reservation={}"
                                + " day={} reserved={} charged={} overage={}",
                        r.userId(), r.id(), r.day(), r.tokens(), charged, value(result));
            }
            return true;
        } catch (RuntimeException e) {
            warn("settle", e);
            return false;
        }
    }

    long secondsUntilReset() {
        long now = clock.millis() / 1000;
        long next = today().plusDays(1).atStartOfDay().toEpochSecond(ZoneOffset.UTC);
        return Math.max(1, next - now);
    }

    LocalDate today() {
        return LocalDate.now(clock.withZone(ZoneOffset.UTC));
    }

    String usedKey(long userId, LocalDate day) {
        return prefix + "{u" + userId + "}:" + day + ":used";
    }

    String overageKey(long userId, LocalDate day) {
        return prefix + "{u" + userId + "}:" + day + ":overage";
    }

    String reservationKey(Reservation r) {
        return prefix + "{u" + r.userId() + "}:res:" + r.id();
    }

    private static void requireUser(long userId) {
        if (userId < 1) {
            throw new IllegalArgumentException("userId must be positive");
        }
    }

    private static long status(List<Long> result) {
        if (result == null || result.isEmpty() || result.get(0) == null) {
            throw new IllegalStateException("budget script returned no status");
        }
        return result.get(0);
    }

    private static long value(List<Long> result) {
        return result.size() > 1 && result.get(1) != null ? result.get(1) : -1;
    }

    @SuppressWarnings("unchecked")
    private static List<Long> longs(List<?> raw) {
        if (raw == null) {
            return null;
        }
        return raw.stream().map(o -> o == null ? null : ((Number) o).longValue()).toList();
    }

    private void warn(String what, RuntimeException e) {
        long now = clock.millis();
        long last = lastWarnMs.get();
        if (now - last >= WARN_INTERVAL_MS && lastWarnMs.compareAndSet(last, now)) {
            // class name only: driver messages can carry host names or credentials
            log.warn("Daily token budget: Redis {} failed ({}); billable AI calls are refused until it recovers",
                    what, e.getClass().getSimpleName());
        }
    }
}
