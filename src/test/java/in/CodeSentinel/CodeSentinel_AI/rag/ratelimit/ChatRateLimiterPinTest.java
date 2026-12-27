package in.CodeSentinel.CodeSentinel_AI.rag.ratelimit;

import in.CodeSentinel.CodeSentinel_AI.common.RateLimitExceededException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.lang.reflect.Constructor;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Phase J: the key-prefix constructor added for the index limiter must leave CHAT exactly as it was: the same Redis
 * key bytes, the same Lua script, the same defaults, the same 429, and Spring still builds chat's limiter through the
 * constructor without a prefix.
 */
class ChatRateLimiterPinTest {

    private static final Instant T0 = Instant.parse("2026-12-19T10:00:10Z");

    @Test
    void chatKeysScriptAndDefaultsAreUnchanged() {
        assertThat(ChatRateLimiter.KEY_PREFIX).isEqualTo("codesentinel:ratelimit:chat:");
        long window = T0.toEpochMilli() / 60_000;
        assertThat(ChatRateLimiter.key(42L, window)).isEqualTo("codesentinel:ratelimit:chat:42:" + window);
        assertThat(ChatRateLimiter.INCREMENT_WITH_TTL.getScriptAsString()).isEqualTo("""
                local count = redis.call('INCR', KEYS[1])
                if redis.call('PTTL', KEYS[1]) < 0 then
                    redis.call('PEXPIRE', KEYS[1], ARGV[1])
                end
                return count
                """);
        assertThat(ChatRateLimitProperties.DEFAULT_MAX_REQUESTS).isEqualTo(20);
        assertThat(ChatRateLimitProperties.DEFAULT_WINDOW).isEqualTo(Duration.ofMinutes(1));
    }

    @Test
    void springBuildsChatWithTheConstructorThatHasNoPrefix() throws Exception {
        Constructor<?> autowired = null;
        for (Constructor<?> c : ChatRateLimiter.class.getDeclaredConstructors()) {
            if (c.isAnnotationPresent(Autowired.class)) {
                autowired = c;
            }
        }
        assertThat(autowired).isNotNull();
        assertThat(autowired.getParameterTypes())
                .containsExactly(StringRedisTemplate.class, ChatRateLimitProperties.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void theChatLimiterSendsExactlyTheOldKeyAndTtlAndRefusesTheTwentyFirstRequest() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        List<String> keys = new ArrayList<>();
        List<String> ttls = new ArrayList<>();
        long[] count = {0};
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(inv -> {
            keys.addAll(inv.getArgument(1));
            ttls.add(String.valueOf((Object) inv.getArgument(2)));
            return ++count[0];
        });
        ChatRateLimiter chat = new ChatRateLimiter(redis, new ChatRateLimitProperties(null, null),
                Clock.fixed(T0, ZoneOffset.UTC));

        for (int i = 0; i < 20; i++) {
            chat.acquire(42L);
        }
        assertThatThrownBy(() -> chat.acquire(42L))
                .isInstanceOf(RateLimitExceededException.class)
                .extracting(e -> ((RateLimitExceededException) e).getRetryAfterSeconds()).isEqualTo(50L);

        long window = T0.toEpochMilli() / 60_000;
        assertThat(keys).hasSize(21).containsOnly("codesentinel:ratelimit:chat:42:" + window);
        assertThat(ttls).containsOnly("60000");
    }

    @Test
    void anotherPrefixMustBeAValidKeyPrefix() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ChatRateLimitProperties p = new ChatRateLimitProperties(1, Duration.ofMinutes(1));
        assertThatThrownBy(() -> new ChatRateLimiter(redis, p, Clock.systemUTC(), Duration.ZERO, "no-colon"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ChatRateLimiter(redis, p, Clock.systemUTC(), Duration.ZERO, " "))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
