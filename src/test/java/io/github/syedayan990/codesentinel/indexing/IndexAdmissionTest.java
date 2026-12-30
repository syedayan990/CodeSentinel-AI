package io.github.syedayan990.codesentinel.indexing;

import io.github.syedayan990.codesentinel.budget.BudgetUnavailableException;
import io.github.syedayan990.codesentinel.budget.DailyTokenLedger;
import io.github.syedayan990.codesentinel.budget.RedisDailyTokenLedger;
import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.common.GlobalExceptionHandler;
import io.github.syedayan990.codesentinel.common.RateLimitExceededException;
import io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimitProperties;
import io.github.syedayan990.codesentinel.repos.Repo;
import io.github.syedayan990.codesentinel.repos.RepoRepository;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Admission of POST /api/repos/{id}/index: 409 while a job is active (before the quota), then the hourly
 * limit (429 + Retry-After, the chat error shape), then the daily indexing budget. Redis is a mock: no real writes.
 */
class IndexAdmissionTest {

    private static final Instant T0 = Instant.parse("2026-12-28T10:15:00Z");
    private static final long USER = 7L;
    private static final long REPO = 1L;

    private static Jwt jwt() {
        return Jwt.withTokenValue("unit-test-placeholder").header("alg", "none").subject(String.valueOf(USER)).build();
    }

    private static IndexJob job() {
        IndexJob j = new IndexJob(REPO, USER);
        ReflectionTestUtils.setField(j, "id", 10L);
        return j;
    }

    /** An index limiter over a mocked Redis that counts per key; the keys it used are recorded. */
    private final List<String> keys = new ArrayList<>();

    @SuppressWarnings("unchecked")
    private IndexRateLimiter limiter(int max) {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        long[] count = {0};
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(inv -> {
            keys.addAll(inv.getArgument(1));
            return ++count[0];
        });
        return new IndexRateLimiter(redis, new ChatRateLimitProperties(max, Duration.ofHours(1)),
                Clock.fixed(T0, ZoneOffset.UTC));
    }

    @Test
    void theSixthRequestInAnHourGets429WithRetryAfterUnderItsOwnKeys() {
        IndexRateLimiter l = limiter(5);
        for (int i = 0; i < 5; i++) {
            l.acquire(USER);
        }
        assertThatThrownBy(() -> l.acquire(USER))
                .isInstanceOf(RateLimitExceededException.class)
                .satisfies(e -> {
                    RateLimitExceededException r = (RateLimitExceededException) e;
                    assertThat(r.getCode()).isEqualTo("RATE_LIMITED");
                    assertThat(r.getRetryAfterSeconds()).isEqualTo(45 * 60);     // until 11:00
                });
        long window = T0.toEpochMilli() / 3_600_000;
        assertThat(keys).containsOnly("codesentinel:ratelimit:index:7:" + window);

        ResponseEntity<ProblemDetail> resp = new GlobalExceptionHandler()
                .handleRateLimitExceeded(new RateLimitExceededException(2700));
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(resp.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("2700");
    }

    @Test
    void theIndexLimitDefaultsToFivePerHourAndIsConfigurable() {
        ChatRateLimitProperties d = IndexRateLimiter.properties(new Binder(new MapConfigurationPropertySource(Map.of())));
        assertThat(d.maxRequests()).isEqualTo(5);
        assertThat(d.window()).isEqualTo(Duration.ofHours(1));
        ChatRateLimitProperties c = IndexRateLimiter.properties(new Binder(new MapConfigurationPropertySource(
                Map.of("app.rate-limit.index.max-requests", "2"))));
        assertThat(c.maxRequests()).isEqualTo(2);
        assertThat(c.window()).isEqualTo(Duration.ofHours(1));     // not chat's 1 minute
    }

    @Test
    void aRequestWhileAJobRunsGets409AndDoesNotUseTheQuota() {
        IndexingService service = mock(IndexingService.class);
        IndexRateLimiter l = mock(IndexRateLimiter.class);
        IndexingBudget budget = mock(IndexingBudget.class);
        doThrow(new ApiException(HttpStatus.CONFLICT, "INDEX_JOB_ALREADY_ACTIVE", "already"))
                .when(service).requireStartable(USER, REPO);

        assertThatThrownBy(() -> new IndexingController(service, l, budget).startIndexing(jwt(), REPO))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getStatus()).isEqualTo(HttpStatus.CONFLICT);
        verify(l, never()).acquire(anyLong());
        verify(budget, never()).requireAvailable(anyLong());
        verify(service, never()).startIndexing(any(), any());
    }

    @Test
    void overTheLimitNoJobIsQueued() {
        IndexingService service = mock(IndexingService.class);
        IndexRateLimiter l = mock(IndexRateLimiter.class);
        doThrow(new RateLimitExceededException(600)).when(l).acquire(USER);

        assertThatThrownBy(() -> new IndexingController(service, l, IndexingBudget.disabled()).startIndexing(jwt(), REPO))
                .isInstanceOf(RateLimitExceededException.class);
        verify(service, never()).startIndexing(any(), any());
    }

    @Test
    void aUsedUpIndexingBudgetGets429WithItsOwnCodeAndNoJob() {
        IndexingService service = mock(IndexingService.class);
        IndexRateLimiter l = mock(IndexRateLimiter.class);
        RedisDailyTokenLedger.Store full = new EmbeddingReuseTest.MemoryLedgerStore() {
            @Override
            public Long get(String key) {
                return 2_000_000L;
            }
        };
        IndexingBudget budget = new IndexingBudget(new RedisDailyTokenLedger(full, 2_000_000,
                Clock.fixed(T0, ZoneOffset.UTC), IndexingBudget.PREFIX, Duration.ofDays(2)));

        assertThatThrownBy(() -> new IndexingController(service, l, budget).startIndexing(jwt(), REPO))
                .isInstanceOf(IndexBudgetExceededException.class)
                .satisfies(e -> {
                    IndexBudgetExceededException b = (IndexBudgetExceededException) e;
                    assertThat(b.getCode()).isEqualTo("INDEX_BUDGET_EXCEEDED");
                    assertThat(b.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                    assertThat(b.getRetryAfterSeconds()).isEqualTo(13 * 3600 + 45 * 60);   // until 00:00 UTC
                });
        verify(service, never()).startIndexing(any(), any());
    }

    @Test
    void aBudgetThatCannotBeCheckedFailsClosed() {
        EmbeddingReuseTest.MemoryLedgerStore down = new EmbeddingReuseTest.MemoryLedgerStore();
        down.down = true;
        IndexingBudget budget = new IndexingBudget(new RedisDailyTokenLedger(down, 2_000_000,
                Clock.fixed(T0, ZoneOffset.UTC), IndexingBudget.PREFIX, Duration.ofDays(2)));
        IndexingService service = mock(IndexingService.class);
        assertThatThrownBy(() -> new IndexingController(service, mock(IndexRateLimiter.class), budget)
                .startIndexing(jwt(), REPO)).isInstanceOf(BudgetUnavailableException.class);
        verify(service, never()).startIndexing(any(), any());
    }

    @Test
    void theAdmissionOrderIsActiveJobThenLimitThenBudgetThenQueue() {
        IndexingService service = mock(IndexingService.class);
        IndexRateLimiter l = mock(IndexRateLimiter.class);
        IndexingBudget budget = mock(IndexingBudget.class);
        when(service.startIndexing(USER, REPO)).thenReturn(job());

        ResponseEntity<IndexJobResponse> resp = new IndexingController(service, l, budget).startIndexing(jwt(), REPO);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        InOrder order = inOrder(service, l, budget);
        order.verify(service).requireStartable(USER, REPO);
        order.verify(l).acquire(USER);
        order.verify(budget).requireAvailable(USER);
        order.verify(service).startIndexing(USER, REPO);
    }

    @Test
    void requireStartableIs404ForAForeignRepositoryAnd409ForAnActiveJob() {
        IndexJobRepository jobs = mock(IndexJobRepository.class);
        RepoRepository repos = mock(RepoRepository.class);
        IndexingService service = new IndexingService(jobs, repos, mock(IndexingQueue.class));
        Repo mine = new Repo(USER, 555L, "owner/name", "main", false);
        ReflectionTestUtils.setField(mine, "id", REPO);
        when(repos.findById(REPO)).thenReturn(Optional.of(mine));

        assertThatThrownBy(() -> service.requireStartable(8L, REPO))
                .extracting(e -> ((ApiException) e).getStatus()).isEqualTo(HttpStatus.NOT_FOUND);

        when(jobs.existsByRepoIdAndStatusIn(eq(REPO), anyCollection())).thenReturn(true);
        assertThatThrownBy(() -> service.requireStartable(USER, REPO))
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("INDEX_JOB_ALREADY_ACTIVE");

        when(jobs.existsByRepoIdAndStatusIn(eq(REPO), anyCollection())).thenReturn(false);
        service.requireStartable(USER, REPO);
        verify(jobs, org.mockito.Mockito.atLeastOnce()).existsByRepoIdAndStatusIn(REPO,
                List.of(IndexJobStatus.QUEUED, IndexJobStatus.RUNNING));
    }

    @Test
    void theIndexingBudgetIsSeparateFromTheChatBudget() {
        assertThat(IndexingBudget.PREFIX).isEqualTo("codesentinel:index-budget:")
                .isNotEqualTo(RedisDailyTokenLedger.DEFAULT_PREFIX);
        assertThat(DailyTokenLedger.class.isAssignableFrom(IndexingBudget.class)).isFalse();
        assertThat(new io.github.syedayan990.codesentinel.budget.BudgetProperties(null, null).dailyIndexTokensPerUser())
                .isEqualTo(2_000_000L);
        assertThatThrownBy(() -> new io.github.syedayan990.codesentinel.budget.BudgetProperties(null, null, 10L))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
