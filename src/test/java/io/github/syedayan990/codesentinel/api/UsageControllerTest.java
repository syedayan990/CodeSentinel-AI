package io.github.syedayan990.codesentinel.api;

import io.github.syedayan990.codesentinel.budget.BudgetProperties;
import io.github.syedayan990.codesentinel.budget.DailyTokenLedger;
import io.github.syedayan990.codesentinel.budget.RedisDailyTokenLedger;
import io.github.syedayan990.codesentinel.indexing.IndexRateLimiter;
import io.github.syedayan990.codesentinel.indexing.IndexingBudget;
import io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimitProperties;
import io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** GET /api/me/usage reads the same ledgers and windows the limits use, and never increments anything. */
class UsageControllerTest {

    private static final Instant NOW = Instant.parse("2026-12-28T10:15:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final long USER = 7L;

    /** The ledger scripts in memory; "used" keys can be pre-filled. */
    static final class Store implements RedisDailyTokenLedger.Store {
        final Map<String, Long> values = new HashMap<>();

        @Override
        public List<Long> reserve(String usedKey, String reservationKey, long amount, long limit, long ttlMs) {
            throw new AssertionError("usage must never reserve");
        }

        @Override
        public List<Long> settle(String reservationKey, String usedKey, String overageKey, long charged, long ttlMs) {
            throw new AssertionError("usage must never settle");
        }

        @Override
        public Long get(String key) {
            return values.entrySet().stream().filter(e -> key.startsWith(e.getKey())).map(Map.Entry::getValue)
                    .findFirst().orElse(null);
        }
    }

    @SuppressWarnings("unchecked")
    private static StringRedisTemplate redis(Map<String, String> counters) {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(inv -> counters.entrySet().stream()
                .filter(e -> ((String) inv.getArgument(0)).startsWith(e.getKey())).map(Map.Entry::getValue)
                .findFirst().orElse(null));
        return redis;
    }

    @Test
    @SuppressWarnings("unchecked")
    void theNumbersAreTheLedgersAndTheWindowsAndNothingIsCounted() {
        Store chatStore = new Store();
        chatStore.values.put("codesentinel:budget:{u7}:", 123_456L);
        Store indexStore = new Store();
        indexStore.values.put("codesentinel:index-budget:{u7}:", 40_000L);
        RedisDailyTokenLedger chat = new RedisDailyTokenLedger(chatStore, 600_000, CLOCK,
                RedisDailyTokenLedger.DEFAULT_PREFIX, Duration.ofDays(2));
        IndexingBudget indexing = new IndexingBudget(new RedisDailyTokenLedger(indexStore, 2_000_000, CLOCK,
                IndexingBudget.PREFIX, Duration.ofDays(2)), 2_000_000);

        StringRedisTemplate redis = redis(Map.of("codesentinel:ratelimit:chat:7:", "3",
                "codesentinel:ratelimit:index:7:", "2"));
        ChatRateLimiter chatLimiter = new ChatRateLimiter(redis, new ChatRateLimitProperties(20, Duration.ofMinutes(1)),
                CLOCK, Duration.ZERO, "codesentinel:ratelimit:chat:");
        IndexRateLimiter indexLimiter = new IndexRateLimiter(redis, new ChatRateLimitProperties(5, Duration.ofHours(1)),
                CLOCK);

        UsageController.Usage u = new UsageController(chat, BudgetProperties.defaults(), indexing, chatLimiter,
                indexLimiter, CLOCK).usage(Jwt.withTokenValue("t").header("alg", "none").subject("7").build());

        assertThat(u.chat().used()).isEqualTo(123_456L);
        assertThat(u.chat().limit()).isEqualTo(600_000L);
        assertThat(u.chat().resetsAt()).isEqualTo(Instant.parse("2026-12-29T00:00:00Z"));
        assertThat(u.indexing().used()).isEqualTo(40_000L);
        assertThat(u.indexing().limit()).isEqualTo(2_000_000L);
        assertThat(u.chatRequests().remaining()).isEqualTo(17);
        assertThat(u.chatRequests().resetsInSeconds()).isEqualTo(60);
        assertThat(u.indexRequests().limit()).isEqualTo(5);
        assertThat(u.indexRequests().remaining()).isEqualTo(3);
        assertThat(u.indexRequests().resetsInSeconds()).isEqualTo(45 * 60);
        verify(redis, never()).execute(any(org.springframework.data.redis.core.script.RedisScript.class), anyList(),
                any(Object[].class));
    }

    @Test
    void aBudgetThatIsOffOrUnreadableIsNullNotAnError() {
        StringRedisTemplate redis = redis(Map.of());
        UsageController.Usage u = new UsageController(DailyTokenLedger.DISABLED, BudgetProperties.defaults(),
                IndexingBudget.disabled(),
                new ChatRateLimiter(redis, new ChatRateLimitProperties(20, Duration.ofMinutes(1)), CLOCK, Duration.ZERO,
                        "codesentinel:ratelimit:chat:"),
                new IndexRateLimiter(redis, new ChatRateLimitProperties(5, Duration.ofHours(1)), CLOCK), CLOCK)
                .usage(Jwt.withTokenValue("t").header("alg", "none").subject("7").build());
        assertThat(u.chat().used()).isNull();
        assertThat(u.indexing().used()).isNull();
        assertThat(u.chatRequests().remaining()).isEqualTo(20);
    }
}
