package in.CodeSentinel.CodeSentinel_AI.auth;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Phase K1: access-token revocation, including decision 3 (Redis down: fail open, logged, counted). */
class AccessTokenRevocationsTest {

    private static final Instant NOW = Instant.parse("2026-12-28T10:00:00Z");

    private static Jwt jwt(String sid, Instant iat) {
        Jwt.Builder b = Jwt.withTokenValue("t").header("alg", "HS256").subject("7").issuedAt(iat)
                .expiresAt(iat.plusSeconds(900));
        if (sid != null) {
            b.claim(JwtService.SESSION_CLAIM, sid);
        }
        return b.build();
    }

    @SuppressWarnings("unchecked")
    private static StringRedisTemplate redis(String sidValue, String validAfter) {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.multiGet(anyList())).thenReturn(Arrays.asList(sidValue, validAfter));
        return redis;
    }

    @Test
    void aRevokedSessionAndTokensIssuedBeforeLogoutAllAreRejectedOthersPass() {
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        AccessTokenRevocations revokedSid = new AccessTokenRevocations(redis("1", null), Duration.ofMinutes(15), clock, null);
        assertThat(revokedSid.isRevoked(jwt("s1", NOW))).isTrue();

        long cut = NOW.getEpochSecond();
        AccessTokenRevocations all = new AccessTokenRevocations(redis(null, String.valueOf(cut)), Duration.ofMinutes(15),
                clock, null);
        assertThat(all.isRevoked(jwt("s1", NOW.minusSeconds(5)))).isTrue();
        assertThat(all.isRevoked(jwt("s1", NOW.plusSeconds(5)))).isFalse();     // signed in again afterwards

        AccessTokenRevocations none = new AccessTokenRevocations(redis(null, null), Duration.ofMinutes(15), clock, null);
        assertThat(none.validate(jwt("s1", NOW)).hasErrors()).isFalse();
        assertThat(none.validate(jwt(null, NOW)).hasErrors()).isFalse();      // tokens without a session (E2E/ITs)
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisDownFailsOpenWithAWarningAndACounterButLocalRevocationsStillApply() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.multiGet(anyList())).thenThrow(new RedisConnectionFailureException("down: password=secret"));
        doThrow(new RedisConnectionFailureException("down")).when(ops).set(anyString(), anyString(), any(Duration.class));
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        AccessTokenRevocations r = new AccessTokenRevocations(redis, Duration.ofMinutes(15),
                Clock.fixed(NOW, ZoneOffset.UTC), meters);
        Logger logger = (Logger) LoggerFactory.getLogger(AccessTokenRevocations.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            assertThat(r.isRevoked(jwt("other", NOW))).isFalse();             // fail open

            r.revokeSession("mine");                                          // Redis write fails ...
            assertThat(r.isRevoked(jwt("mine", NOW))).isTrue();               // ... but this instance remembers
            r.revokeUser(7L);
            assertThat(r.isRevoked(jwt("other", NOW.minusSeconds(1)))).isTrue();

            assertThat(meters.counter(AccessTokenRevocations.UNAVAILABLE_METRIC, "op", "read").count()).isEqualTo(1);
            assertThat(meters.counter(AccessTokenRevocations.UNAVAILABLE_METRIC, "op", "write").count()).isEqualTo(2);
            assertThat(logs.list).hasSize(1);                                 // rate-limited WARN
            assertThat(logs.list.get(0).getFormattedMessage())
                    .contains("failing open").doesNotContain("password").doesNotContain("secret");
        } finally {
            logger.detachAppender(logs);
        }
    }
}
