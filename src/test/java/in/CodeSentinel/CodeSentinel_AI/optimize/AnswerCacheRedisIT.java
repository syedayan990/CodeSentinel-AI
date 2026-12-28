package in.CodeSentinel.CodeSentinel_AI.optimize;

import in.CodeSentinel.CodeSentinel_AI.rag.api.ChatAnswer;
import in.CodeSentinel.CodeSentinel_AI.repos.Repo;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Part 10: the exact answer cache on a REAL Redis. Opt-in and guarded exactly like RedisDailyTokenLedgerIT:
 * {@code -Dcodesentinel.budget.test.redis=localhost:PORT}, loopback only, never 6380 (the application's Redis), 6379 or
 * {@code REDIS_PORT}, no password, EMPTY at start. Every key it writes is under the answer-cache prefix.
 */
@EnabledIfSystemProperty(named = AnswerCacheRedisIT.PROPERTY, matches = ".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AnswerCacheRedisIT {

    static final String PROPERTY = "codesentinel.budget.test.redis";
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1");
    private static final String QUESTION = "What does OwnerController.processFindForm return?";

    private final List<LettuceConnectionFactory> factories = new ArrayList<>();
    private StringRedisTemplate redis;
    private JdbcTemplate jdbc;

    @BeforeAll
    void connectToTheDisposableRedis() {
        String target = System.getProperty(PROPERTY).strip();
        int colon = target.lastIndexOf(':');
        if (colon < 1) {
            throw new IllegalStateException("Refusing Redis test target: expected host:port");
        }
        String host = target.substring(0, colon).toLowerCase(Locale.ROOT);
        int port = Integer.parseInt(target.substring(colon + 1));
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
        jdbc = mock(JdbcTemplate.class);
    }

    @AfterAll
    void close() {
        factories.forEach(LettuceConnectionFactory::destroy);
    }

    private StringRedisTemplate template(String host, int port) {
        LettuceConnectionFactory f = new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, port),
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(1)).build());
        f.afterPropertiesSet();
        f.start();
        factories.add(f);
        return new StringRedisTemplate(f);
    }

    private AnswerCache cache(StringRedisTemplate t, Duration ttl) {
        return new AnswerCache(t, jdbc, JsonMapper.builder().build(), new OptimizationProperties(true,
                new OptimizationProperties.Cache(true, false, ttl, null, null, null), null, null, null));
    }

    @Test
    void aGroundedAnswerRoundTripsWithItsTtlUnderTheCachePrefixOnly() {
        AnswerCache cache = cache(redis, Duration.ofMinutes(10));
        Repo repo = AnswerCacheTest.repo(10, 7, AnswerCacheTest.SHA);
        cache.store(repo, QUESTION, null, AnswerCacheTest.good());

        assertThat(cache.exact(repo, "what does OwnerController.processFindForm return")).hasValueSatisfying(h -> {
            assertThat(h.answeredBy()).isEqualTo(ChatAnswer.BY_CACHE);
            assertThat(h.answer().answer()).isEqualTo(AnswerCacheTest.good().answer());
            assertThat(h.answer().citations()).isEqualTo(AnswerCacheTest.good().citations());
        });
        String key = AnswerCache.exactKey(10, AnswerCacheTest.SHA, QUESTION);
        Long ttlSeconds = redis.getExpire(key);
        assertThat(ttlSeconds).isNotNull().isBetween(1L, 600L);
        // Phase O0: was the literal "codesentinel:cache:answer:v1:"; Phase H bumped AnswerCache.VERSION to v2 (the payload
        // gained suggestions). The production prefix (version + prompt version) keeps this check exact without going stale.
        assertThat(AnswerCache.KEY_PREFIX).startsWith("codesentinel:cache:answer:");
        assertThat(redis.keys("*")).allMatch(k -> k.startsWith(AnswerCache.KEY_PREFIX));
        assertThat(redis.opsForValue().get(key)).doesNotContainIgnoringCase("what does");
        verifyNoInteractions(jdbc);                         // semantic cache off: no SQL at all
    }

    @Test
    void anUngroundedAnswerWritesNothingAndATamperedEntryIsRemoved() {
        AnswerCache cache = cache(redis, Duration.ofMinutes(10));
        Repo repo = AnswerCacheTest.repo(11, 7, AnswerCacheTest.SHA);
        cache.store(repo, QUESTION, null, AnswerCacheTest.answer(true, false,
                List.of(AnswerCacheTest.citation(1, AnswerCacheTest.SHA)), "x [1]"));
        String key = AnswerCache.exactKey(11, AnswerCacheTest.SHA, QUESTION);
        assertThat(redis.hasKey(key)).isFalse();

        redis.opsForValue().set(key, "{\"answer\":\"x\",\"found\":true,\"grounded\":false,\"citations\":[],\"model\":null}");
        assertThat(cache.exact(repo, QUESTION)).isEmpty();
        assertThat(redis.hasKey(key)).isFalse();
    }

    @Test
    void anUnreachableRedisIsACacheMissWithoutAnError() {
        StringRedisTemplate closed = template("127.0.0.1", 1);
        AnswerCache cache = cache(closed, Duration.ofMinutes(10));
        Repo repo = AnswerCacheTest.repo(12, 7, AnswerCacheTest.SHA);

        long start = System.nanoTime();
        cache.store(repo, QUESTION, null, AnswerCacheTest.good());
        assertThat(cache.exact(repo, QUESTION)).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(30));
    }
}
