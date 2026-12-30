package io.github.syedayan990.codesentinel.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Single-use, short-lived login hand-off between the GitHub OAuth callback and the frontend.
 *
 * <p>After GitHub sign-in succeeds, {@link #issue(Long)} creates a random 256-bit code. The success handler puts
 * it in an HttpOnly cookie (never in a URL). The frontend then calls {@code POST /api/auth/exchange}; the browser
 * sends the cookie, and {@link #consume(String)} returns the user id exactly once. Only a SHA-256 hash of the code
 * is stored in Redis, so reading Redis does not give a usable code. Neither the CodeSentinel JWT nor the GitHub
 * token is ever part of the hand-off.
 */
@Component
public class LoginHandoffStore {

    static final String KEY_PREFIX = "auth:login-handoff:";

    /** base64url of 32 random bytes, no padding. */
    private static final Pattern CODE = Pattern.compile("^[A-Za-z0-9_-]{43}$");

    /** GET + DEL in one step, so a code can never be redeemed twice (works on any Redis version). */
    private static final DefaultRedisScript<String> GET_AND_DELETE = new DefaultRedisScript<>(
            "local v = redis.call('GET', KEYS[1]); if v then redis.call('DEL', KEYS[1]) end; return v",
            String.class);

    private final StringRedisTemplate redis;
    private final Duration ttl;
    private final SecureRandom random = new SecureRandom();

    public LoginHandoffStore(
            StringRedisTemplate redis,
            @Value("${app.auth.handoff-ttl:60s}") Duration ttl
    ) {
        if (ttl == null || ttl.isZero() || ttl.isNegative() || ttl.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("app.auth.handoff-ttl must be between 1s and 5m");
        }
        this.redis = redis;
        this.ttl = ttl;
    }

    public Duration ttl() {
        return ttl;
    }

    /** Creates a fresh code for this user and returns it (the caller puts it in the hand-off cookie). */
    public String issue(Long userId) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("Invalid user ID");
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String code = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        redis.opsForValue().set(key(code), String.valueOf(userId), ttl);
        return code;
    }

    /** The user id for a valid, unexpired, unused code; empty otherwise. The code is spent either way. */
    public Optional<Long> consume(String code) {
        if (code == null || !CODE.matcher(code).matches()) {
            return Optional.empty();
        }
        String value = redis.execute(GET_AND_DELETE, List.of(key(code)));
        if (value == null) {
            return Optional.empty();
        }
        try {
            long userId = Long.parseLong(value);
            return userId > 0 ? Optional.of(userId) : Optional.empty();
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    static String key(String code) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(code.getBytes(StandardCharsets.US_ASCII));
            return KEY_PREFIX + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
