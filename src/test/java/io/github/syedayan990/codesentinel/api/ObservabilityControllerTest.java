package io.github.syedayan990.codesentinel.api;

import io.github.syedayan990.codesentinel.budget.BudgetProperties;
import io.github.syedayan990.codesentinel.budget.DailyTokenLedger;
import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.indexing.IndexRateLimiter;
import io.github.syedayan990.codesentinel.indexing.IndexingBudget;
import io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimitProperties;
import io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * GET /api/me/observability with a fake query layer (no database): days bounds, UTC day buckets, aggregation,
 * owner scoping (only the JWT subject is ever queried) and "numbers only" in the response. The SQL itself is checked
 * for its user and time filters here and run against Postgres in the opt-in AnswerPolicySqlPostgresIT.
 */
class ObservabilityControllerTest {

    private static final Instant NOW = Instant.parse("2026-12-28T20:30:00Z");     // 02:00 IST on the 29th
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    /** Records which user and since-instant every query was asked for. */
    static final class FakeQueries extends ObservabilityQueries {
        final List<Long> users = new ArrayList<>();
        final Set<Instant> since = new HashSet<>();

        FakeQueries() {
            super(null);
        }

        private void seen(long user, Instant from) {
            users.add(user);
            if (from != null) {
                since.add(from);
            }
        }

        @Override
        public List<StatusCount> repos(long userId) {
            seen(userId, null);
            return List.of(new StatusCount("READY", null, 2, 0), new StatusCount("FAILED", null, 1, 0));
        }

        @Override
        public IndexTotals indexTotals(long userId, Instant from) {
            seen(userId, from);
            return new IndexTotals(5, 4, 1, 0, 9800, 210, 41000, 12, 1);
        }

        @Override
        public List<IndexDay> indexDays(long userId, Instant from) {
            seen(userId, from);
            return List.of(new IndexDay(LocalDate.parse("2026-12-24"), 2, 4900, 100, 20000),
                    new IndexDay(LocalDate.parse("2026-12-28"), 3, 4900, 110, 21000));
        }

        @Override
        public List<StatusCount> runs(long userId, Instant from) {
            seen(userId, from);
            return List.of(new StatusCount("COMPLETED", "REVIEW", 3, 39000), new StatusCount("CANCELLED", "REVIEW", 1, 1000),
                    new StatusCount("COMPLETED", "ACTION", 1, 12000));
        }

        @Override
        public List<RunDay> runDays(long userId, Instant from) {
            seen(userId, from);
            return List.of(new RunDay(LocalDate.parse("2026-12-27"), 5, 52000));
        }

        @Override
        public List<StatusCount> approvals(long userId, Instant from) {
            seen(userId, from);
            return List.of(new StatusCount("APPROVED", null, 2, 0), new StatusCount("PENDING", null, 1, 0));
        }

        @Override
        public List<StatusCount> executions(long userId, Instant from) {
            seen(userId, from);
            return List.of(new StatusCount("DONE", null, 2, 0));
        }
    }

    @SuppressWarnings("unchecked")
    private static UsageController usage() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenReturn(null);
        return new UsageController(DailyTokenLedger.DISABLED, BudgetProperties.defaults(), IndexingBudget.disabled(),
                new ChatRateLimiter(redis, new ChatRateLimitProperties(20, Duration.ofMinutes(1)), CLOCK, Duration.ZERO,
                        "codesentinel:ratelimit:chat:"),
                new IndexRateLimiter(redis, new ChatRateLimitProperties(5, Duration.ofHours(1)), CLOCK), CLOCK);
    }

    private static Jwt jwt(long user) {
        return Jwt.withTokenValue("t").header("alg", "none").subject(String.valueOf(user)).build();
    }

    @Test
    void theLastSevenUtcDaysAreAggregatedForTheSignedInUserOnly() {
        FakeQueries q = new FakeQueries();
        ObservabilityController.Observability o = new ObservabilityController(q, usage(), CLOCK).observability(jwt(7), 7);

        assertThat(o.dayZone()).isEqualTo("UTC");
        assertThat(o.from()).isEqualTo(LocalDate.parse("2026-12-22"));
        assertThat(o.to()).isEqualTo(LocalDate.parse("2026-12-28"));               // the UTC day, not IST's 29th
        assertThat(q.users).isNotEmpty().containsOnly(7L);
        assertThat(q.since).containsOnly(Instant.parse("2026-12-22T00:00:00Z"));

        assertThat(o.repos()).containsEntry("READY", 2L).containsEntry("FAILED", 1L);
        assertThat(o.indexing().chunksReused()).isEqualTo(9800);
        assertThat(o.indexing().embeddingTokens()).isEqualTo(41000);
        assertThat(o.indexing().perDay()).hasSize(7);
        assertThat(o.indexing().perDay().get(2).day()).isEqualTo(LocalDate.parse("2026-12-24"));
        assertThat(o.indexing().perDay().get(2).jobs()).isEqualTo(2);
        assertThat(o.indexing().perDay().get(0).jobs()).isZero();                  // days without jobs are zero

        assertThat(o.agentRuns().total()).isEqualTo(5);
        assertThat(o.agentRuns().tokens()).isEqualTo(52000);
        assertThat(o.agentRuns().byStatus()).containsEntry("COMPLETED", 4L).containsEntry("CANCELLED", 1L);
        assertThat(o.agentRuns().byKind()).containsEntry("REVIEW", 4L).containsEntry("ACTION", 1L);
        assertThat(o.agentRuns().perDay()).hasSize(7);
        assertThat(o.approvals().byStatus()).containsEntry("APPROVED", 2L);
        assertThat(o.approvals().executions()).containsEntry("DONE", 2L);
        assertThat(o.today().chatRequests().remaining()).isEqualTo(20);
    }

    @Test
    void daysOutsideOneToThirtyAre400() {
        ObservabilityController c = new ObservabilityController(new FakeQueries(), usage(), CLOCK);
        for (int bad : new int[]{0, -1, 31, 365}) {
            assertThatThrownBy(() -> c.observability(jwt(7), bad))
                    .isInstanceOf(ApiException.class)
                    .satisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.BAD_REQUEST))
                    .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("INVALID_DAYS"));
        }
        assertThat(c.observability(jwt(7), 1).indexing().perDay()).hasSize(1);
        assertThat(c.observability(jwt(7), 30).indexing().perDay()).hasSize(30);
    }

    @Test
    void theResponseCarriesNumbersDatesAndEnumKeysOnly() {
        Set<Type> seen = new HashSet<>();
        List<String> textFields = new ArrayList<>();
        walk(ObservabilityController.Observability.class, "", seen, textFields);
        // the only String components are the fixed day zone; maps are enum key -> count
        assertThat(textFields).containsExactly(".dayZone");
    }

    private static void walk(Type type, String path, Set<Type> seen, List<String> textFields) {
        if (type instanceof ParameterizedType p) {
            for (Type arg : p.getActualTypeArguments()) {
                if (Map.class.isAssignableFrom((Class<?>) p.getRawType()) && arg == String.class) {
                    continue;                                                   // map keys: enum names
                }
                walk(arg, path, seen, textFields);
            }
            return;
        }
        if (type == String.class) {
            textFields.add(path);                                               // every String field, wherever it is
            return;
        }
        if (!(type instanceof Class<?> c) || !c.isRecord() || !seen.add(c)) {
            return;                                                             // numbers, dates, instants
        }
        for (RecordComponent rc : c.getRecordComponents()) {
            walk(rc.getGenericType(), path + "." + rc.getName(), seen, textFields);
        }
    }

    @Test
    void everyQueryIsFilteredByUserAndTimeAndReadsNoText() {
        for (String name : List.of("INDEX_TOTALS", "INDEX_DAYS", "RUNS", "RUN_DAYS", "APPROVALS", "EXECUTIONS", "REPOS")) {
            String sql = (String) ReflectionTestUtils.getField(ObservabilityQueries.class, name);
            assertThat(sql).as(name).containsPattern("(^|\\s|\\.)user_id = \\?");
            if (!name.equals("REPOS")) {
                assertThat(sql).as(name).contains("created_at >= ?");
            }
            assertThat(sql).as(name).doesNotContain("code_chunks", "goal", "body", "title", "content", "full_name",
                    "result", "payload");
        }
        assertThat((String) ReflectionTestUtils.getField(ObservabilityQueries.class, "INDEX_DAYS"))
                .contains("AT TIME ZONE 'UTC'");
    }
}
