package in.CodeSentinel.CodeSentinel_AI.auth;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Phase K: revocation of still-valid access JWTs (they live at most {@code app.jwt.expiry}, 15 min).
 *
 * <ul>
 *   <li>Logout revokes one sign-in session: its {@code sid} is denied until every token of it has expired
 *       ({@code codesentinel:auth:revoked-sid:<sid>}, TTL = access lifetime + skew).</li>
 *   <li>Logout-all (and refresh-token theft) revokes every token of the user issued up to now
 *       ({@code codesentinel:auth:valid-after:<userId>} = epoch second; a token with {@code iat <=} it is rejected).</li>
 * </ul>
 *
 * <p><b>Redis down: fail OPEN</b> (decision 3): the check passes, a WARN is logged (at most once a minute, never a
 * token) and {@value #UNAVAILABLE_METRIC} is counted. Revocations made on THIS instance are also kept in memory and
 * always enforced. Refresh tokens stay authoritative in Postgres, so a revoked session cannot be renewed anyway.
 * Only ids and epoch seconds are stored.
 */
@Component
public class AccessTokenRevocations implements OAuth2TokenValidator<Jwt> {

    private static final Logger log = LoggerFactory.getLogger(AccessTokenRevocations.class);

    static final String SID_PREFIX = "codesentinel:auth:revoked-sid:";
    static final String USER_PREFIX = "codesentinel:auth:valid-after:";
    static final String UNAVAILABLE_METRIC = "codesentinel.auth.revocation.unavailable";
    private static final Duration SKEW = Duration.ofSeconds(30);
    private static final long WARN_INTERVAL_MS = 60_000;

    private static final OAuth2Error REVOKED = new OAuth2Error("invalid_token", "The token was revoked.", null);

    private final StringRedisTemplate redis;
    private final Duration ttl;
    private final Clock clock;
    private final MeterRegistry meters;
    private final Map<String, Instant> localSids = new ConcurrentHashMap<>();
    private final Map<Long, long[]> localValidAfter = new ConcurrentHashMap<>();   // {validAfterSecond, expiresMs}
    private final AtomicLong lastWarnMs = new AtomicLong(Long.MIN_VALUE / 2);

    @Autowired
    public AccessTokenRevocations(StringRedisTemplate redis, JwtProperties jwt, ObjectProvider<MeterRegistry> meters) {
        this(redis, jwt.expiry(), Clock.systemUTC(), meters.getIfAvailable());
    }

    public AccessTokenRevocations(StringRedisTemplate redis, Duration accessLifetime, Clock clock, MeterRegistry meters) {
        this.redis = redis;
        this.ttl = accessLifetime.plus(SKEW);
        this.clock = clock;
        this.meters = meters;
    }

    /** Denies every access token of the sign-in session {@code sid} until they have all expired. */
    public void revokeSession(String sid) {
        if (sid == null || sid.isBlank()) {
            return;
        }
        localSids.put(sid, clock.instant().plus(ttl));
        try {
            redis.opsForValue().set(SID_PREFIX + sid, "1", ttl);
        } catch (RuntimeException e) {
            unavailable("write", e);
        }
    }

    /** Denies every access token of {@code userId} issued up to now (logout-all, refresh-token theft). */
    public void revokeUser(long userId) {
        long second = clock.instant().getEpochSecond();
        localValidAfter.put(userId, new long[]{second, clock.millis() + ttl.toMillis()});
        try {
            redis.opsForValue().set(USER_PREFIX + userId, String.valueOf(second), ttl);
        } catch (RuntimeException e) {
            unavailable("write", e);
        }
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt jwt) {
        return isRevoked(jwt) ? OAuth2TokenValidatorResult.failure(REVOKED) : OAuth2TokenValidatorResult.success();
    }

    boolean isRevoked(Jwt jwt) {
        String sid = jwt.getClaimAsString(JwtService.SESSION_CLAIM);
        Long userId = userId(jwt.getSubject());
        Instant iat = jwt.getIssuedAt();
        long iatSecond = iat == null ? Long.MIN_VALUE : iat.getEpochSecond();

        if (revokedLocally(sid, userId, iatSecond)) {
            return true;
        }
        try {
            List<String> keys = Arrays.asList(
                    sid == null ? SID_PREFIX + "-" : SID_PREFIX + sid,
                    userId == null ? USER_PREFIX + "-" : USER_PREFIX + userId);
            List<String> values = redis.opsForValue().multiGet(keys);
            if (values == null) {
                return false;
            }
            if (sid != null && values.size() > 0 && values.get(0) != null) {
                return true;
            }
            if (userId != null && values.size() > 1 && values.get(1) != null) {
                return iatSecond <= Long.parseLong(values.get(1));
            }
            return false;
        } catch (RuntimeException e) {
            unavailable("read", e);
            return false;      // fail open (decision 3); local revocations were checked above
        }
    }

    private boolean revokedLocally(String sid, Long userId, long iatSecond) {
        Instant now = clock.instant();
        if (sid != null) {
            Instant until = localSids.get(sid);
            if (until != null) {
                if (until.isAfter(now)) {
                    return true;
                }
                localSids.remove(sid, until);
            }
        }
        if (userId != null) {
            long[] v = localValidAfter.get(userId);
            if (v != null) {
                if (v[1] > clock.millis()) {
                    return iatSecond <= v[0];
                }
                localValidAfter.remove(userId, v);
            }
        }
        return false;
    }

    private void unavailable(String op, RuntimeException e) {
        if (meters != null) {
            meters.counter(UNAVAILABLE_METRIC, "op", op).increment();
        }
        long now = clock.millis();
        long last = lastWarnMs.get();
        if (now - last >= WARN_INTERVAL_MS && lastWarnMs.compareAndSet(last, now)) {
            // exception class only: driver messages can carry connection details; never a token
            log.warn("Access-token revocation store unavailable ({} {}); failing open, local revocations still apply",
                    op, e.getClass().getSimpleName());
        }
    }

    private static Long userId(String subject) {
        try {
            return subject == null ? null : Long.parseLong(subject);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
