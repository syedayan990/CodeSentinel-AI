package io.github.syedayan990.codesentinel.budget;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * In-memory {@link DailyTokenLedger} for offline tests: same accounting rules as the Redis ledger (charge at
 * reservation, adjust once at settlement), plus switches to refuse (budget used up) or fail (store unavailable).
 * Thread-safe enough for the tests (synchronized).
 */
public class RecordingLedger implements DailyTokenLedger {

    public record Settlement(Reservation reservation, long charged) {
    }

    private final long limit;
    private long used;
    public boolean unavailable;
    public final List<Reservation> reservations = new ArrayList<>();
    public final List<String> purposes = new ArrayList<>();
    public final List<Settlement> settlements = new ArrayList<>();
    private final Map<String, Boolean> settled = new LinkedHashMap<>();

    public RecordingLedger(long limit) {
        this.limit = limit;
    }

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public synchronized Reservation reserve(long userId, long tokens, String purpose) {
        if (unavailable) {
            throw new BudgetUnavailableException();
        }
        if (used + tokens > limit) {
            throw new DailyBudgetExceededException(3600);
        }
        used += tokens;
        Reservation r = new Reservation(UUID.randomUUID().toString(), userId, LocalDate.of(2026, 12, 24), tokens);
        reservations.add(r);
        purposes.add(purpose);
        return r;
    }

    @Override
    public synchronized void settle(Reservation reservation, long chargedTokens) {
        settlements.add(new Settlement(reservation, chargedTokens));
        if (settled.putIfAbsent(reservation.id(), true) == null) {
            used += chargedTokens - reservation.tokens();
        }
    }

    @Override
    public synchronized void requireAvailable(long userId) {
        if (unavailable) {
            throw new BudgetUnavailableException();
        }
        if (used >= limit) {
            throw new DailyBudgetExceededException(3600);
        }
    }

    public synchronized long used() {
        return used;
    }

    /** Every reservation was settled exactly once. */
    public synchronized boolean allSettledOnce() {
        return settlements.size() == reservations.size()
                && settlements.stream().map(s -> s.reservation().id()).distinct().count() == reservations.size();
    }
}
