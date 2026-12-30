package io.github.syedayan990.codesentinel.auth;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.user.User;
import io.github.syedayan990.codesentinel.user.UserRepository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Sign-in sessions that survive a reload.
 *
 * <ul>
 *   <li>{@link #start}: at the login hand-off, a new session (refresh-token family) and its first refresh token
 *       (256 random bits, returned only to be put in the HttpOnly cookie) plus an access JWT carrying the session id.
 *       </li>
 *   <li>{@link #refresh}: rotation. The presented token is revoked and replaced (same family); a new access JWT is
 *       returned. A token that was replaced at most {@code app.auth.refresh-grace} ago (another tab refreshed at the
 *       same moment) gets an access JWT but no new refresh token, while its family is still live. Any other use of a
 *       revoked token is a theft signal: the whole family and its access tokens are revoked.</li>
 *   <li>{@link #logout} / {@link #logoutAll}: revoke the family / every family, and their access tokens.</li>
 * </ul>
 * Only SHA-256 hashes are stored. Logs carry user ids and outcomes, never a token.
 */
@Service
public class AuthSessionService {

    private static final Logger log = LoggerFactory.getLogger(AuthSessionService.class);

    /** base64url of 32 random bytes, no padding. */
    private static final Pattern TOKEN = Pattern.compile("^[A-Za-z0-9_-]{43}$");

    public static final String INVALID_CODE = "REFRESH_INVALID";
    static final String INVALID_MESSAGE = "Your session has ended. Sign in with GitHub again.";

    /** A started or refreshed session. {@code refreshToken} is null after a grace-window refresh (no new cookie). */
    public record Session(JwtService.IssuedToken access, String refreshToken, Duration refreshMaxAge) {
    }

    private sealed interface Outcome permits Rotated, Grace, Invalid {
    }

    private record Rotated(long userId, UUID familyId, String token, Duration maxAge) implements Outcome {
    }

    private record Grace(long userId, UUID familyId) implements Outcome {
    }

    private record Invalid(Long revokedUserId, UUID revokedFamily) implements Outcome {
    }

    private final RefreshTokenStore store;
    private final UserRepository users;
    private final JwtService jwt;
    private final AccessTokenRevocations revocations;
    private final TransactionOperations tx;
    private final Clock clock;
    private final Duration refreshTtl;
    private final Duration sessionMaxAge;
    private final Duration grace;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public AuthSessionService(RefreshTokenStore store, UserRepository users, JwtService jwt,
                              AccessTokenRevocations revocations, PlatformTransactionManager txManager,
                              @Value("${app.auth.refresh-ttl:7d}") Duration refreshTtl,
                              @Value("${app.auth.session-max-age:30d}") Duration sessionMaxAge,
                              @Value("${app.auth.refresh-grace:10s}") Duration grace) {
        this(store, users, jwt, revocations, new TransactionTemplate(txManager), Clock.systemUTC(), refreshTtl,
                sessionMaxAge, grace);
    }

    public AuthSessionService(RefreshTokenStore store, UserRepository users, JwtService jwt,
                              AccessTokenRevocations revocations, TransactionOperations tx, Clock clock,
                              Duration refreshTtl, Duration sessionMaxAge, Duration grace) {
        if (refreshTtl == null || refreshTtl.isNegative() || refreshTtl.isZero()) {
            throw new IllegalArgumentException("app.auth.refresh-ttl must be positive");
        }
        if (sessionMaxAge == null || sessionMaxAge.compareTo(refreshTtl) < 0) {
            throw new IllegalArgumentException("app.auth.session-max-age must be at least app.auth.refresh-ttl");
        }
        if (grace == null || grace.isNegative() || grace.compareTo(Duration.ofMinutes(1)) > 0) {
            throw new IllegalArgumentException("app.auth.refresh-grace must be between 0 and 1m");
        }
        this.store = store;
        this.users = users;
        this.jwt = jwt;
        this.revocations = revocations;
        this.tx = tx;
        this.clock = clock;
        this.refreshTtl = refreshTtl;
        this.sessionMaxAge = sessionMaxAge;
        this.grace = grace;
    }

    /** A new sign-in session for {@code user} (called by the login hand-off exchange). */
    public Session start(User user) {
        Instant now = clock.instant();
        UUID family = UUID.randomUUID();
        String token = newToken();
        Instant familyExpires = now.plus(sessionMaxAge);
        Instant expires = min(now.plus(refreshTtl), familyExpires);
        store.insert(user.getId(), family, hash(token), expires, familyExpires);
        return new Session(jwt.issue(user, family), token, Duration.between(now, expires));
    }

    /**
     * Rotates the refresh token.
     *
     * @throws ApiException 401 {@value #INVALID_CODE} for a missing, malformed, unknown, expired or revoked token
     */
    public Session refresh(String token) {
        if (token == null || !TOKEN.matcher(token).matches()) {
            throw invalid();
        }
        String hash = hash(token);
        Outcome outcome = tx.execute(status -> decide(hash));

        if (outcome instanceof Invalid inv) {
            if (inv.revokedFamily() != null) {
                revocations.revokeSession(inv.revokedFamily().toString());
                log.warn("Refresh token reused after rotation: session revoked userId={}", inv.revokedUserId());
            }
            throw invalid();
        }
        long userId = outcome instanceof Rotated r ? r.userId() : ((Grace) outcome).userId();
        UUID family = outcome instanceof Rotated r ? r.familyId() : ((Grace) outcome).familyId();
        User user = users.findById(userId).orElseThrow(AuthSessionService::invalid);
        JwtService.IssuedToken access = jwt.issue(user, family);
        return outcome instanceof Rotated r
                ? new Session(access, r.token(), r.maxAge())
                : new Session(access, null, null);
    }

    private Outcome decide(String hash) {
        Instant now = clock.instant();
        Optional<RefreshTokenStore.Row> found = store.findForUpdate(hash);
        if (found.isEmpty()) {
            return new Invalid(null, null);
        }
        RefreshTokenStore.Row row = found.get();
        if (!now.isBefore(row.familyExpiresAt()) || !now.isBefore(row.expiresAt())) {
            return new Invalid(null, null);
        }
        if (row.revokedAt() != null) {
            boolean justReplaced = row.replacedById() != null
                    && !now.isAfter(row.revokedAt().plus(grace))
                    && store.familyActive(row.familyId());
            if (justReplaced) {
                store.touch(row.id(), now);
                return new Grace(row.userId(), row.familyId());
            }
            // a revoked token used again: logged out (nothing more to do) or stolen (revoke the whole family)
            if (store.revokeFamily(row.familyId(), now) > 0) {
                return new Invalid(row.userId(), row.familyId());
            }
            return new Invalid(null, row.replacedById() != null ? row.familyId() : null);
        }
        String next = newToken();
        Instant expires = min(now.plus(refreshTtl), row.familyExpiresAt());
        long newId = store.insert(row.userId(), row.familyId(), hash(next), expires, row.familyExpiresAt());
        if (!store.markReplaced(row.id(), newId, now)) {
            throw new IllegalStateException("refresh token changed while locked");
        }
        return new Rotated(row.userId(), row.familyId(), next, Duration.between(now, expires));
    }

    /** Ends the session of this refresh token (idempotent; an unknown token is ignored). */
    public void logout(String token) {
        if (token == null || !TOKEN.matcher(token).matches()) {
            return;
        }
        String hash = hash(token);
        UUID family = tx.execute(status -> store.findForUpdate(hash).map(row -> {
            store.revokeFamily(row.familyId(), clock.instant());
            return row.familyId();
        }).orElse(null));
        if (family != null) {
            revocations.revokeSession(family.toString());
        }
    }

    /** Ends every session of the user, and every access token issued to it so far. */
    public void logoutAll(long userId) {
        List<UUID> families = tx.execute(status -> store.revokeAllOfUser(userId, clock.instant()));
        if (families != null) {
            families.forEach(f -> revocations.revokeSession(f.toString()));
        }
        revocations.revokeUser(userId);
    }

    private String newToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    static ApiException invalid() {
        return new ApiException(HttpStatus.UNAUTHORIZED, INVALID_CODE, INVALID_MESSAGE);
    }
}
