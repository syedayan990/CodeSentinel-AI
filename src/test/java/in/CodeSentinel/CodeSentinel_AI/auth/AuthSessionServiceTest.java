package in.CodeSentinel.CodeSentinel_AI.auth;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.user.User;
import in.CodeSentinel.CodeSentinel_AI.user.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.transaction.support.TransactionOperations;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Phase K1: refresh-token rotation, grace window, theft detection, logout and logout-all, with an in-memory store,
 * an in-memory Redis for access-token revocation, a fake clock and the real JWT encoder/decoder. No database, no
 * Redis server.
 */
class AuthSessionServiceTest {

    private static final String SECRET = "unit-test-only-hs256-secret-not-real-0123456789";

    /** refresh_tokens in memory, with the same semantics as JdbcRefreshTokenStore. */
    static final class MemoryStore implements RefreshTokenStore {
        final Map<Long, Row> rows = new HashMap<>();
        final Map<String, Long> byHash = new HashMap<>();
        long seq;

        @Override
        public long insert(long userId, UUID familyId, String tokenHash, Instant expiresAt, Instant familyExpiresAt) {
            long id = ++seq;
            rows.put(id, new Row(id, userId, familyId, expiresAt, familyExpiresAt, null, null));
            byHash.put(tokenHash, id);
            return id;
        }

        @Override
        public Optional<Row> findForUpdate(String tokenHash) {
            Long id = byHash.get(tokenHash);
            return id == null ? Optional.empty() : Optional.of(rows.get(id));
        }

        @Override
        public boolean markReplaced(long oldId, long newId, Instant now) {
            Row r = rows.get(oldId);
            if (r.revokedAt() != null) {
                return false;
            }
            rows.put(oldId, new Row(r.id(), r.userId(), r.familyId(), r.expiresAt(), r.familyExpiresAt(), now, newId));
            return true;
        }

        @Override
        public void touch(long id, Instant now) {
        }

        @Override
        public boolean familyActive(UUID familyId) {
            return rows.values().stream().anyMatch(r -> r.familyId().equals(familyId) && r.revokedAt() == null);
        }

        @Override
        public int revokeFamily(UUID familyId, Instant now) {
            int n = 0;
            for (Row r : List.copyOf(rows.values())) {
                if (r.familyId().equals(familyId) && r.revokedAt() == null) {
                    rows.put(r.id(), new Row(r.id(), r.userId(), r.familyId(), r.expiresAt(), r.familyExpiresAt(), now,
                            r.replacedById()));
                    n++;
                }
            }
            return n;
        }

        @Override
        public List<UUID> revokeAllOfUser(long userId, Instant now) {
            List<UUID> families = rows.values().stream()
                    .filter(r -> r.userId() == userId && r.revokedAt() == null).map(Row::familyId).distinct().toList();
            families.forEach(f -> revokeFamily(f, now));
            return families;
        }
    }

    static final class FakeClock extends Clock {
        // a little behind real time: JwtService stamps iat with the real clock
        final AtomicLong millis = new AtomicLong(System.currentTimeMillis() - 60_000);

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
            return Instant.ofEpochMilli(millis.get());
        }

        void advance(Duration d) {
            millis.addAndGet(d.toMillis());
        }
    }

    private final MemoryStore store = new MemoryStore();
    private final FakeClock clock = new FakeClock();
    private final Map<String, String> redisValues = new HashMap<>();
    private final UserRepository users = mock(UserRepository.class);
    private final User user = mock(User.class);
    private AccessTokenRevocations revocations;
    private AuthSessionService sessions;
    private JwtDecoder decoder;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        org.mockito.Mockito.doAnswer(inv -> redisValues.put(inv.getArgument(0), inv.getArgument(1)))
                .when(ops).set(anyString(), anyString(), any(Duration.class));
        when(ops.multiGet(anyList())).thenAnswer(inv -> {
            List<String> out = new ArrayList<>();
            for (Object k : (List<Object>) inv.getArgument(0)) {
                out.add(redisValues.get((String) k));
            }
            return out;
        });
        revocations = new AccessTokenRevocations(redis, Duration.ofMinutes(15), clock, null);

        JwtProperties props = new JwtProperties(SECRET, Duration.ofMinutes(15), "codesentinel");
        SecretKeySpec key = new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        JwtService jwt = new JwtService(new NimbusJwtEncoder(new ImmutableSecret<>(key)), props);
        decoder = new JwtConfig(props).jwtDecoder(new org.springframework.beans.factory.ObjectProvider<>() {
            @Override
            public AccessTokenRevocations getObject() {
                return revocations;
            }

            @Override
            public AccessTokenRevocations getIfAvailable() {
                return revocations;
            }
        });

        when(user.getId()).thenReturn(7L);
        when(user.getLogin()).thenReturn("octo");
        when(user.getRole()).thenReturn(in.CodeSentinel.CodeSentinel_AI.user.Role.values()[0]);
        when(users.findById(7L)).thenReturn(Optional.of(user));
        sessions = new AuthSessionService(store, users, jwt, revocations, TransactionOperations.withoutTransaction(),
                clock, Duration.ofDays(7), Duration.ofDays(30), Duration.ofSeconds(10));
    }

    private static void assertInvalid(Runnable r) {
        assertThatThrownBy(r::run).isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo(AuthSessionService.INVALID_CODE))
                .satisfies(e -> assertThat(((ApiException) e).getStatus().value()).isEqualTo(401));
    }

    @Test
    void aSessionStartsWithA256BitRefreshTokenAndAnAccessTokenWithAudIssAndSid() {
        AuthSessionService.Session s = sessions.start(user);

        assertThat(s.refreshToken()).matches("[A-Za-z0-9_-]{43}");
        assertThat(s.refreshMaxAge()).isEqualTo(Duration.ofDays(7));
        assertThat(store.byHash).containsOnlyKeys(AuthSessionService.hash(s.refreshToken()))
                .doesNotContainKey(s.refreshToken());           // only the hash is stored
        Jwt jwt = decoder.decode(s.access().accessToken());
        assertThat(jwt.getAudience()).containsExactly("codesentinel-api");
        assertThat(jwt.getClaimAsString("iss")).isEqualTo("codesentinel");
        assertThat(jwt.getClaimAsString(JwtService.SESSION_CLAIM)).isNotBlank();
    }

    @Test
    void refreshRotatesAndTheOldTokenThenFailsOnceTheGraceWindowHasPassed() {
        AuthSessionService.Session first = sessions.start(user);
        clock.advance(Duration.ofMinutes(20));

        AuthSessionService.Session second = sessions.refresh(first.refreshToken());
        assertThat(second.refreshToken()).isNotEqualTo(first.refreshToken());
        assertThat(decoder.decode(second.access().accessToken()).getSubject()).isEqualTo("7");

        clock.advance(Duration.ofSeconds(11));
        assertInvalid(() -> sessions.refresh(first.refreshToken()));
    }

    @Test
    void aSecondTabWithinTheGraceWindowGetsAnAccessTokenButNoNewCookie() {
        AuthSessionService.Session first = sessions.start(user);
        AuthSessionService.Session tabA = sessions.refresh(first.refreshToken());
        clock.advance(Duration.ofSeconds(3));

        AuthSessionService.Session tabB = sessions.refresh(first.refreshToken());

        assertThat(tabB.refreshToken()).isNull();
        assertThat(tabB.refreshMaxAge()).isNull();
        assertThat(decoder.decode(tabB.access().accessToken()).getClaimAsString(JwtService.SESSION_CLAIM))
                .isEqualTo(decoder.decode(tabA.access().accessToken()).getClaimAsString(JwtService.SESSION_CLAIM));
        // tab A's new token keeps working
        assertThat(sessions.refresh(tabA.refreshToken()).refreshToken()).isNotNull();
    }

    @Test
    void reuseAfterTheGraceWindowRevokesTheWholeFamilyAndItsAccessTokensWithoutLoggingATokenValue() {
        Logger logger = (Logger) LoggerFactory.getLogger(AuthSessionService.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            AuthSessionService.Session first = sessions.start(user);
            AuthSessionService.Session thief = sessions.refresh(first.refreshToken());
            String access = thief.access().accessToken();
            clock.advance(Duration.ofSeconds(30));

            assertInvalid(() -> sessions.refresh(first.refreshToken()));      // the legitimate user's old token

            assertInvalid(() -> sessions.refresh(thief.refreshToken()));      // the whole family is gone
            assertThatThrownBy(() -> decoder.decode(access))
                    .hasMessageContaining("revoked");
            assertThat(logs.list).anyMatch(e -> e.getFormattedMessage().contains("reused"))
                    .noneMatch(e -> e.getFormattedMessage().contains(first.refreshToken())
                            || e.getFormattedMessage().contains(thief.refreshToken())
                            || e.getFormattedMessage().contains(access));
        } finally {
            logger.detachAppender(logs);
        }
    }

    @Test
    void unknownMalformedExpiredAndOverAgeTokensAre401() {
        assertInvalid(() -> sessions.refresh(null));
        assertInvalid(() -> sessions.refresh("not-a-token"));
        assertInvalid(() -> sessions.refresh("A".repeat(43)));

        AuthSessionService.Session s = sessions.start(user);
        clock.advance(Duration.ofDays(7));
        assertInvalid(() -> sessions.refresh(s.refreshToken()));
    }

    @Test
    void theSessionNeverOutlivesItsAbsoluteMaximumAge() {
        AuthSessionService.Session s = sessions.start(user);
        for (int i = 0; i < 4; i++) {                    // refreshed every 6 days: day 24
            clock.advance(Duration.ofDays(6));
            s = sessions.refresh(s.refreshToken());
        }
        clock.advance(Duration.ofDays(4));                // day 28: only 2 days of the 30 are left
        s = sessions.refresh(s.refreshToken());
        assertThat(s.refreshMaxAge()).isEqualTo(Duration.ofDays(2));
        clock.advance(s.refreshMaxAge());
        String last = s.refreshToken();
        assertInvalid(() -> sessions.refresh(last));
    }

    @Test
    void logoutRevokesTheSessionAndItsAccessTokensAndIsIdempotent() {
        AuthSessionService.Session s = sessions.start(user);
        String access = s.access().accessToken();
        assertThat(decoder.decode(access).getSubject()).isEqualTo("7");

        sessions.logout(s.refreshToken());
        sessions.logout(s.refreshToken());
        sessions.logout(null);
        sessions.logout("A".repeat(43));

        assertInvalid(() -> sessions.refresh(s.refreshToken()));
        assertThatThrownBy(() -> decoder.decode(access)).hasMessageContaining("revoked");
    }

    @Test
    void aLoggedOutSessionGetsNoGraceEvenForAJustReplacedToken() {
        AuthSessionService.Session first = sessions.start(user);
        AuthSessionService.Session next = sessions.refresh(first.refreshToken());
        sessions.logout(next.refreshToken());
        clock.advance(Duration.ofSeconds(2));
        assertInvalid(() -> sessions.refresh(first.refreshToken()));
    }

    @Test
    void logoutAllEndsEverySessionAndRejectsEveryAccessTokenIssuedSoFar() {
        AuthSessionService.Session laptop = sessions.start(user);
        AuthSessionService.Session phone = sessions.start(user);
        clock.advance(Duration.ofSeconds(1));

        sessions.logoutAll(7L);

        assertInvalid(() -> sessions.refresh(laptop.refreshToken()));
        assertInvalid(() -> sessions.refresh(phone.refreshToken()));
        assertThatThrownBy(() -> decoder.decode(laptop.access().accessToken())).hasMessageContaining("revoked");
        assertThatThrownBy(() -> decoder.decode(phone.access().accessToken())).hasMessageContaining("revoked");

        clock.advance(Duration.ofSeconds(2));
        AuthSessionService.Session again = sessions.start(user);            // signing in again works
        assertThat(decoder.decode(again.access().accessToken()).getSubject()).isEqualTo("7");
    }

    @Test
    void invalidLifetimesFailAtStartup() {
        JwtService jwt = mock(JwtService.class);
        TransactionOperations tx = TransactionOperations.withoutTransaction();
        assertThatThrownBy(() -> new AuthSessionService(store, users, jwt, revocations, tx, clock, Duration.ZERO,
                Duration.ofDays(30), Duration.ofSeconds(10))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthSessionService(store, users, jwt, revocations, tx, clock, Duration.ofDays(7),
                Duration.ofDays(1), Duration.ofSeconds(10))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthSessionService(store, users, jwt, revocations, tx, clock, Duration.ofDays(7),
                Duration.ofDays(30), Duration.ofMinutes(5))).isInstanceOf(IllegalArgumentException.class);
    }
}
