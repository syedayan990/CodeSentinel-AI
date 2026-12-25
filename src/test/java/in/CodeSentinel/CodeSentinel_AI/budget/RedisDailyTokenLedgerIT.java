package in.CodeSentinel.CodeSentinel_AI.budget;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterAll;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Part 10 Stage 2: {@link RedisDailyTokenLedger} against a REAL, DISPOSABLE Redis (atomicity, idempotency,
 * multi-instance sharing, outage and recovery).
 *
 * <p>Opt-in and guarded: runs only with {@code -Dcodesentinel.budget.test.redis=localhost:PORT}; refuses any host
 * other than loopback, refuses port 6380 (the application's Redis container), 6379 and the port in
 * {@code REDIS_PORT}, connects WITHOUT a password, and refuses a server that is not empty at start. Every key is
 * under a random per-run prefix. Never point it at the application's Redis.
 *
 * <pre>
 * docker run -d --rm --name cs-budget-it-redis -p 127.0.0.1:56379:6379 redis:7.4-alpine
 * .\mvnw.cmd -o test "-Dtest=RedisDailyTokenLedgerIT" "-Dsurefire.failIfNoSpecifiedTests=false"
 *     "-Dcodesentinel.budget.test.redis=localhost:56379"
 * </pre>
 */
@EnabledIfSystemProperty(named = RedisDailyTokenLedgerIT.PROPERTY, matches = ".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisDailyTokenLedgerIT {

    static final String PROPERTY = "codesentinel.budget.test.redis";
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "[::1]");
    private static final long USER = 7L;

    private final List<LettuceConnectionFactory> factories = new ArrayList<>();
    private StringRedisTemplate redis;
    private String host;
    private int port;
    private String prefix;

    @BeforeAll
    void connectToTheDisposableRedis() {
        String target = System.getProperty(PROPERTY).strip();
        int colon = target.lastIndexOf(':');
        if (colon < 1) {
            throw new IllegalStateException("Refusing Redis test target: expected host:port");
        }
        host = target.substring(0, colon).toLowerCase();
        port = Integer.parseInt(target.substring(colon + 1));
        if (!LOOPBACK.contains(host)) {
            throw new IllegalStateException("Refusing Redis test target: host must be loopback");
        }
        String appPort = System.getenv("REDIS_PORT");
        if (port == 6380 || port == 6379 || String.valueOf(port).equals(appPort == null ? "" : appPort.strip())) {
            throw new IllegalStateException("Refusing Redis test target: port " + port + " may be the application's Redis");
        }
        redis = template(host, port);
        Long size = redis.execute((RedisCallback<Long>) c -> c.serverCommands().dbSize());
        if (size == null || size != 0) {
            throw new IllegalStateException("Refusing Redis test target: the server is not empty (" + size + " keys)");
        }
    }

    @AfterAll
    void close() {
        factories.forEach(LettuceConnectionFactory::destroy);
    }

    @BeforeEach
    void freshPrefix() {
        prefix = "cstest:" + UUID.randomUUID() + ":";
    }

    private StringRedisTemplate template(String h, int p) {
        LettuceConnectionFactory f = new LettuceConnectionFactory(new RedisStandaloneConfiguration(h, p),
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(2)).build());
        f.afterPropertiesSet();
        f.start();
        factories.add(f);
        return new StringRedisTemplate(f);
    }

    private RedisDailyTokenLedger ledger(StringRedisTemplate t, long limit) {
        return new RedisDailyTokenLedger(RedisDailyTokenLedger.store(t), limit, Clock.systemUTC(), prefix,
                RedisDailyTokenLedger.DEFAULT_TTL);
    }

    /** A store that can be switched off to simulate a Redis outage around the REAL store. */
    static final class ToggleStore implements RedisDailyTokenLedger.Store {
        final RedisDailyTokenLedger.Store real;
        final AtomicBoolean down = new AtomicBoolean();

        ToggleStore(RedisDailyTokenLedger.Store real) {
            this.real = real;
        }

        private void check() {
            if (down.get()) {
                throw new org.springframework.data.redis.RedisConnectionFailureException("simulated outage");
            }
        }

        @Override
        public List<Long> reserve(String usedKey, String reservationKey, long amount, long limit, long ttlMs) {
            check();
            return real.reserve(usedKey, reservationKey, amount, limit, ttlMs);
        }

        @Override
        public List<Long> settle(String reservationKey, String usedKey, String overageKey, long charged, long ttlMs) {
            check();
            return real.settle(reservationKey, usedKey, overageKey, charged, ttlMs);
        }

        @Override
        public Long get(String key) {
            check();
            return real.get(key);
        }
    }

    /** A clock that can be moved. */
    static final class MutableClock extends Clock {
        volatile Instant now;

        MutableClock(Instant now) {
            this.now = now;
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
    }

    // ------------------------------------------------------------------ A. atomic reservation

    @Test
    void twoConcurrentCallsCompeteForTheRemainingBudget() throws Exception {
        RedisDailyTokenLedger ledger = ledger(redis, 1_000);
        List<Callable<Boolean>> calls = List.of(() -> tryReserve(ledger, 600), () -> tryReserve(ledger, 600));
        List<Boolean> results = runTogether(calls);
        assertThat(results).containsExactlyInAnyOrder(true, false);
        assertThat(ledger.usedToday(USER)).isEqualTo(600);
    }

    @Test
    void manySimultaneousRequestsNeverOverspendTheSharedBudget() throws Exception {
        RedisDailyTokenLedger ledger = ledger(redis, 10_000);
        List<Callable<Boolean>> calls = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            calls.add(() -> tryReserve(ledger, 250));
        }
        long granted = runTogether(calls).stream().filter(b -> b).count();
        assertThat(granted).isEqualTo(40);                       // exactly 10,000 / 250
        assertThat(ledger.usedToday(USER)).isEqualTo(10_000);    // never above the limit

        // uneven amounts: whatever is granted fits, and the total equals the grants
        RedisDailyTokenLedger other = ledger(redis, 10_000);
        long user2 = 8L;
        List<Callable<Boolean>> uneven = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            uneven.add(() -> {
                try {
                    other.reserve(user2, 333, "it");
                    return true;
                } catch (DailyBudgetExceededException e) {
                    return false;
                }
            });
        }
        long ok = runTogether(uneven).stream().filter(b -> b).count();
        assertThat(other.usedToday(user2)).isEqualTo(ok * 333).isLessThanOrEqualTo(10_000);
        assertThat(ok).isEqualTo(10_000 / 333);
    }

    @Test
    void partialUsageReturnsTheUnusedReservationAndSettlementIsIdempotent() {
        RedisDailyTokenLedger ledger = ledger(redis, 10_000);
        DailyTokenLedger.Reservation r = ledger.reserve(USER, 1_000, "it");
        assertThat(ledger.usedToday(USER)).isEqualTo(1_000);    // charged at reservation

        ledger.settle(r, 300);
        assertThat(ledger.usedToday(USER)).isEqualTo(300);      // 700 returned

        ledger.settle(r, 900);                                   // duplicate settlement: no change
        ledger.settle(r, 300);
        assertThat(ledger.usedToday(USER)).isEqualTo(300);
        assertThat(redis.opsForHash().get(ledger.reservationKey(r), "state")).isEqualTo("SETTLED");
        assertThat(redis.opsForHash().get(ledger.reservationKey(r), "charged")).isEqualTo("300");
    }

    @Test
    void unknownUsageIsChargedInFullAndExtraUsageIsCharged() {
        RedisDailyTokenLedger ledger = ledger(redis, 10_000);
        DailyTokenLedger.Reservation unknown = ledger.reserve(USER, 1_000, "it");
        ledger.settleUnknown(unknown);
        assertThat(ledger.usedToday(USER)).isEqualTo(1_000);

        DailyTokenLedger.Reservation over = ledger.reserve(USER, 500, "it");
        ledger.settle(over, 800);                                // the provider reported more than reserved
        assertThat(ledger.usedToday(USER)).isEqualTo(1_800);
    }

    @Test
    void aRefusedReservationChangesNothingAndCarriesRetryAfter() {
        RedisDailyTokenLedger ledger = ledger(redis, 1_000);
        ledger.reserve(USER, 900, "it");
        assertThatThrownBy(() -> ledger.reserve(USER, 200, "it"))
                .isInstanceOfSatisfying(DailyBudgetExceededException.class, e -> {
                    assertThat(e.getCode()).isEqualTo("DAILY_TOKEN_BUDGET_EXCEEDED");
                    assertThat(e.getRetryAfterSeconds()).isBetween(1L, 86_400L);
                });
        assertThat(ledger.usedToday(USER)).isEqualTo(900);
        ledger.reserve(USER, 100, "it");                         // exactly the remainder still fits
        assertThatThrownBy(() -> ledger.requireAvailable(USER)).isInstanceOf(DailyBudgetExceededException.class);
    }

    @Test
    void aDuplicateReservationIdIsRejectedAndKeysExpire() {
        RedisDailyTokenLedger ledger = ledger(redis, 10_000);
        RedisDailyTokenLedger.Store store = RedisDailyTokenLedger.store(redis);
        DailyTokenLedger.Reservation r = new DailyTokenLedger.Reservation("dup", USER, ledger.today(), 100);
        String used = ledger.usedKey(USER, ledger.today());
        assertThat(store.reserve(used, ledger.reservationKey(r), 100, 10_000, 60_000).get(0)).isEqualTo(1L);
        assertThat(store.reserve(used, ledger.reservationKey(r), 100, 10_000, 60_000).get(0)).isEqualTo(-2L);
        assertThat(ledger.usedToday(USER)).isEqualTo(100);
        assertThat(redis.getExpire(used, TimeUnit.MILLISECONDS)).isPositive();
        assertThat(redis.getExpire(ledger.reservationKey(r), TimeUnit.MILLISECONDS)).isPositive();
    }

    // ------------------------------------------------------------------ B. multi-instance, outage, recovery

    @Test
    void twoApplicationInstancesShareOneBudget() {
        RedisDailyTokenLedger instanceA = ledger(template(host, port), 10_000);   // separate connections
        RedisDailyTokenLedger instanceB = ledger(template(host, port), 10_000);

        DailyTokenLedger.Reservation a = instanceA.reserve(USER, 6_000, "it");
        assertThatThrownBy(() -> instanceB.reserve(USER, 5_000, "it")).isInstanceOf(DailyBudgetExceededException.class);
        DailyTokenLedger.Reservation b = instanceB.reserve(USER, 4_000, "it");
        assertThat(instanceA.usedToday(USER)).isEqualTo(10_000);

        instanceA.settle(a, 1_000);                               // A's refund is visible to B
        assertThat(instanceB.usedToday(USER)).isEqualTo(5_000);
        instanceB.reserve(USER, 5_000, "it");
        instanceB.settle(b, 4_000);
        assertThat(instanceA.usedToday(USER)).isEqualTo(10_000);
    }

    @Test
    void twoClientsReservingConcurrentlyNeverExceedTheSharedLimit() throws Exception {
        // two independent clients: each ledger has its own connection factory, like two application instances
        RedisDailyTokenLedger clientA = ledger(template(host, port), 10_000);
        RedisDailyTokenLedger clientB = ledger(template(host, port), 10_000);
        List<Callable<Boolean>> calls = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            RedisDailyTokenLedger client = i % 2 == 0 ? clientA : clientB;   // alternate the clients
            calls.add(() -> tryReserve(client, 250));
        }

        List<Boolean> results = runTogether(calls);   // all released by one latch

        long granted = results.stream().filter(b -> b).count();
        long grantedA = 0;
        long grantedB = 0;
        for (int i = 0; i < results.size(); i++) {
            if (results.get(i)) {
                if (i % 2 == 0) {
                    grantedA++;
                } else {
                    grantedB++;
                }
            }
        }
        assertThat(granted).isEqualTo(40);                         // exactly 10,000 / 250
        assertThat(clientA.usedToday(USER)).isEqualTo(10_000);     // both clients see the one shared total
        assertThat(clientB.usedToday(USER)).isEqualTo(10_000);
        assertThat(grantedA).as("client A grants").isPositive();
        assertThat(grantedB).as("client B grants").isPositive();
        assertThat(grantedA + grantedB).isEqualTo(40);
    }

    @Test
    void concurrentDuplicateSettlementsChargeExactlyOnce() throws Exception {
        RedisDailyTokenLedger clientA = ledger(template(host, port), 10_000);
        RedisDailyTokenLedger clientB = ledger(template(host, port), 10_000);
        DailyTokenLedger.Reservation r = clientA.reserve(USER, 4_000, "it");
        assertThat(clientB.usedToday(USER)).isEqualTo(4_000);

        // 32 simultaneous settlements of the SAME reservation, across both clients, each with a different charge
        List<Long> charges = new ArrayList<>();
        List<Callable<Boolean>> calls = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            long charge = 100L * (i + 1);                         // 100 .. 3,200, all within the reservation
            charges.add(charge);
            RedisDailyTokenLedger client = i % 2 == 0 ? clientA : clientB;
            calls.add(() -> {
                client.settle(r, charge);
                return true;
            });
        }

        runTogether(calls);

        // exactly one settlement was applied: the total equals the recorded charge, which is one of the 32
        String state = (String) redis.opsForHash().get(clientA.reservationKey(r), "state");
        long applied = Long.parseLong((String) redis.opsForHash().get(clientA.reservationKey(r), "charged"));
        assertThat(state).isEqualTo("SETTLED");
        assertThat(charges).contains(applied);
        assertThat(clientA.usedToday(USER)).isEqualTo(applied);
        assertThat(clientB.usedToday(USER)).isEqualTo(applied);
        assertThat(clientA.pendingSettlements()).isZero();       // nothing failed and was queued for retry
        assertThat(clientB.pendingSettlements()).isZero();

        // any later settlement of the same reservation changes nothing
        clientA.settle(r, 3_999);
        clientB.settle(r, 1);
        clientB.settleUnknown(r);
        assertThat(clientA.usedToday(USER)).isEqualTo(applied);
        assertThat(redis.opsForHash().get(clientA.reservationKey(r), "charged")).isEqualTo(String.valueOf(applied));
    }

    // ------------------------------------------------------------------ Stage D: overage and the strict boundary

    @Test
    void anOverageIsChargedInFullCountedSeparatelyAndLoggedWithoutContent() {
        RedisDailyTokenLedger ledger = ledger(redis, 10_000);
        Logger ledgerLog = (Logger) LoggerFactory.getLogger(RedisDailyTokenLedger.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        ledgerLog.addAppender(logs);
        try {
            DailyTokenLedger.Reservation r = ledger.reserve(USER, 1_000, "it");

            ledger.settle(r, 1_500);                                   // the provider billed more than reserved

            assertThat(ledger.usedToday(USER)).isEqualTo(1_500);      // the real usage is charged, never capped
            assertThat(ledger.overageToday(USER)).isEqualTo(500);     // and the excess is counted separately
            assertThat(redis.opsForHash().get(ledger.reservationKey(r), "state")).isEqualTo("SETTLED");
            assertThat(redis.opsForHash().get(ledger.reservationKey(r), "charged")).isEqualTo("1500");
            assertThat(redis.getExpire(ledger.overageKey(USER, ledger.today()), TimeUnit.MILLISECONDS)).isPositive();

            ledger.settle(r, 9_999);                                   // idempotent: no second charge, no second overage
            assertThat(ledger.usedToday(USER)).isEqualTo(1_500);
            assertThat(ledger.overageToday(USER)).isEqualTo(500);

            List<ILoggingEvent> errors = logs.list.stream().filter(e -> e.getLevel() == Level.ERROR).toList();
            assertThat(errors).singleElement().satisfies(e -> assertThat(e.getFormattedMessage())
                    .contains("OVERAGE", "userId=" + USER, "reserved=1000", "charged=1500", "overage=500")
                    .doesNotContain("prompt").doesNotContain("question"));
        } finally {
            ledgerLog.detachAppender(logs);
        }
    }

    @Test
    void refundsAndExactSettlementsNeverRecordOverage() {
        RedisDailyTokenLedger ledger = ledger(redis, 10_000);
        ledger.settle(ledger.reserve(USER, 1_000, "it"), 1_000);     // exactly the reservation
        ledger.settle(ledger.reserve(USER, 1_000, "it"), 300);       // a refund of 700
        ledger.settleUnknown(ledger.reserve(USER, 1_000, "it"));     // unknown usage: the full reservation
        assertThat(ledger.usedToday(USER)).isEqualTo(1_000 + 300 + 1_000);
        assertThat(ledger.overageToday(USER)).isZero();
    }

    @Test
    void whileUsageStaysWithinItsReservationsTheDailyLimitHoldsForActualUsage() throws Exception {
        RedisDailyTokenLedger clientA = ledger(template(host, port), 10_000);
        RedisDailyTokenLedger clientB = ledger(template(host, port), 10_000);
        List<DailyTokenLedger.Reservation> granted = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Callable<Boolean>> reserve = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            RedisDailyTokenLedger client = i % 2 == 0 ? clientA : clientB;
            reserve.add(() -> {
                try {
                    granted.add(client.reserve(USER, 400, "it"));
                    return true;
                } catch (DailyBudgetExceededException e) {
                    return false;
                }
            });
        }
        runTogether(reserve);
        assertThat(granted).hasSize(25);                               // 10,000 / 400
        assertThat(clientA.usedToday(USER)).isEqualTo(10_000);

        // every call used at most what it reserved (100..400), settled concurrently from both clients
        List<Callable<Boolean>> settle = new ArrayList<>();
        long expected = 0;
        for (int i = 0; i < granted.size(); i++) {
            DailyTokenLedger.Reservation r = granted.get(i);
            long actual = 100L + (i * 37L) % 301;                      // always <= 400
            expected += actual;
            RedisDailyTokenLedger client = i % 2 == 0 ? clientA : clientB;
            settle.add(() -> {
                client.settle(r, actual);
                return true;
            });
        }
        runTogether(settle);

        assertThat(clientB.usedToday(USER)).isEqualTo(expected).isLessThanOrEqualTo(10_000);
        assertThat(clientA.overageToday(USER)).isZero();
        // the refunded room is usable again, exactly up to the limit and not one token further
        long room = 10_000 - expected;
        clientA.reserve(USER, room, "it");
        assertThatThrownBy(() -> clientB.reserve(USER, 1, "it")).isInstanceOf(DailyBudgetExceededException.class);
        assertThat(clientA.usedToday(USER)).isEqualTo(10_000);
    }

    @Test
    void anOveragePastTheLimitIsStillChargedAndThenEveryNewCallIsRefused() {
        RedisDailyTokenLedger ledger = ledger(redis, 1_000);
        DailyTokenLedger.Reservation r = ledger.reserve(USER, 1_000, "it");
        ledger.settle(r, 1_300);                                       // an assumption broke: billed 300 over

        assertThat(ledger.usedToday(USER)).isEqualTo(1_300);          // recorded, not discarded
        assertThat(ledger.overageToday(USER)).isEqualTo(300);
        assertThatThrownBy(() -> ledger.reserve(USER, 1, "it")).isInstanceOf(DailyBudgetExceededException.class);
        assertThatThrownBy(() -> ledger.requireAvailable(USER)).isInstanceOf(DailyBudgetExceededException.class);
    }

    @Test
    void redisUnavailableRefusesTheCallAndTheModelIsNeverCalled() {
        StringRedisTemplate dead = template("localhost", 1);      // nothing listens on port 1
        RedisDailyTokenLedger ledger = ledger(dead, 10_000);

        assertThatThrownBy(() -> ledger.reserve(USER, 100, "it")).isInstanceOf(BudgetUnavailableException.class)
                .hasMessage(BudgetUnavailableException.MESSAGE);
        assertThatThrownBy(() -> ledger.requireAvailable(USER)).isInstanceOf(BudgetUnavailableException.class);

        CallAdvisorChain chain = mock(CallAdvisorChain.class);
        ChatClientRequest request = ChatClientRequest.builder().prompt(new Prompt(new UserMessage("q")))
                .context(Map.of(BudgetAdvisor.USER_ID, USER)).build();
        assertThatThrownBy(() -> new BudgetAdvisor(ledger, 1_000).adviseCall(request, chain))
                .isInstanceOf(BudgetUnavailableException.class);
        verify(chain, never()).nextCall(any());
    }

    @Test
    void redisRecoveryReconcilesSettlementsThatFailedDuringTheOutage() {
        ToggleStore store = new ToggleStore(RedisDailyTokenLedger.store(redis));
        RedisDailyTokenLedger ledger = new RedisDailyTokenLedger(store, 10_000, Clock.systemUTC(), prefix,
                RedisDailyTokenLedger.DEFAULT_TTL);
        DailyTokenLedger.Reservation r = ledger.reserve(USER, 1_000, "it");

        store.down.set(true);
        ledger.settle(r, 300);                                    // cannot reach Redis: kept charged in full
        assertThat(ledger.pendingSettlements()).isEqualTo(1);
        assertThatThrownBy(() -> ledger.reserve(USER, 10, "it")).isInstanceOf(BudgetUnavailableException.class);
        assertThat(ledger(redis, 10_000).usedToday(USER)).isEqualTo(1_000);   // the shared total, seen directly

        store.down.set(false);
        ledger.requireAvailable(USER);                            // the next operation reconciles
        assertThat(ledger.pendingSettlements()).isZero();
        assertThat(ledger.usedToday(USER)).isEqualTo(300);
        ledger.settle(r, 300);                                    // and stays idempotent
        assertThat(ledger.usedToday(USER)).isEqualTo(300);
    }

    @Test
    void aCrashedWorkersReservationStaysChargedAndARestartNeverChargesItTwice() {
        RedisDailyTokenLedger before = ledger(redis, 10_000);
        DailyTokenLedger.Reservation inFlight = before.reserve(USER, 2_000, "it");   // then the process dies

        RedisDailyTokenLedger after = ledger(template(host, port), 10_000);           // the restarted instance
        assertThat(after.usedToday(USER)).isEqualTo(2_000);       // nothing lost
        DailyTokenLedger.Reservation fresh = after.reserve(USER, 500, "it");
        after.settle(fresh, 400);
        assertThat(after.usedToday(USER)).isEqualTo(2_400);       // nothing charged twice

        // if the actual usage of the crashed call is known later, it can still be settled, once
        after.settle(inFlight, 700);
        after.settle(inFlight, 700);
        assertThat(after.usedToday(USER)).isEqualTo(1_100);

        // an unknown (never stored, or expired) reservation changes nothing: its charge is final
        after.settle(new DailyTokenLedger.Reservation(UUID.randomUUID().toString(), USER, after.today(), 999), 1);
        assertThat(after.usedToday(USER)).isEqualTo(1_100);
    }

    @Test
    void theDayResetsAtUtcMidnightAndASettlementUsesTheDayOfItsReservation() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-24T23:59:58Z"));
        RedisDailyTokenLedger ledger = new RedisDailyTokenLedger(RedisDailyTokenLedger.store(redis), 1_000, clock,
                prefix, RedisDailyTokenLedger.DEFAULT_TTL);
        assertThat(ledger.secondsUntilReset()).isEqualTo(2);
        DailyTokenLedger.Reservation r = ledger.reserve(USER, 1_000, "it");
        assertThatThrownBy(() -> ledger.reserve(USER, 1, "it")).isInstanceOf(DailyBudgetExceededException.class);

        clock.now = Instant.parse("2026-12-25T00:00:01Z");       // a new UTC day: a fresh budget
        assertThat(ledger.usedToday(USER)).isZero();
        ledger.reserve(USER, 1_000, "it");

        ledger.settle(r, 100);                                   // refunds the 24th, not the 25th
        assertThat(redis.opsForValue().get(ledger.usedKey(USER, LocalDate.of(2026, 12, 24)))).isEqualTo("100");
        assertThat(ledger.usedToday(USER)).isEqualTo(1_000);
    }

    // ------------------------------------------------------------------ helpers

    private static boolean tryReserve(RedisDailyTokenLedger ledger, long tokens) {
        try {
            ledger.reserve(USER, tokens, "it");
            return true;
        } catch (DailyBudgetExceededException e) {
            return false;
        }
    }

    /** Starts all calls at the same instant (one latch) and returns their results. */
    private static List<Boolean> runTogether(List<Callable<Boolean>> calls) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(64, calls.size()));
        try {
            CountDownLatch go = new CountDownLatch(1);
            AtomicInteger ready = new AtomicInteger();
            List<Future<Boolean>> futures = new ArrayList<>();
            for (Callable<Boolean> c : calls) {
                futures.add(pool.submit(() -> {
                    ready.incrementAndGet();
                    go.await();
                    return c.call();
                }));
            }
            while (ready.get() < Math.min(64, calls.size())) {
                Thread.onSpinWait();
            }
            go.countDown();
            List<Boolean> out = new ArrayList<>();
            for (Future<Boolean> f : futures) {
                out.add(f.get(30, TimeUnit.SECONDS));
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }
}
