package io.github.syedayan990.codesentinel.e2e;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import io.github.syedayan990.codesentinel.auth.JwtProperties;
import io.github.syedayan990.codesentinel.auth.JwtService;
import io.github.syedayan990.codesentinel.user.User;
import io.github.syedayan990.codesentinel.user.UserRepository;
import io.github.syedayan990.codesentinel.vault.TokenVault;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import javax.crypto.spec.SecretKeySpec;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Seeds the E2E identities into the DISPOSABLE database only and issues their tokens with the application's own
 * {@link JwtService} (same claims, issuer, HS256 key and authentication converter as production). The fake GitHub
 * tokens are stored through the real {@link TokenVault} (AES-GCM). No endpoint is added: tokens leave this JVM only
 * through the owner-only hand-off files.
 */
final class E2eSeedAndTokens {

    record Seeded(Map<String, Long> userIds, Map<String, String> tokens, String wrongSecretToken) {
        @Override
        public String toString() {
            return "Seeded[users=" + userIds.keySet() + "]";          // never print tokens
        }
    }

    private E2eSeedAndTokens() {
    }

    static Seeded seed(JdbcTemplate jdbc, UserRepository users, TokenVault vault, JwtService jwt, JwtProperties props) {
        Map<String, Long> ids = new LinkedHashMap<>();
        Map<String, String> tokens = new LinkedHashMap<>();
        for (E2eFixtures.User u : E2eFixtures.USERS) {
            Long id = jdbc.queryForObject("INSERT INTO users (github_id, login, name) VALUES (?, ?, ?) RETURNING id", Long.class,
                    u.githubId(), u.login(), "E2E " + u.login());
            vault.store(id, TokenVault.GITHUB, u.fakeGitHubToken(), u.scopes().replace(" ", ""), null);
            User user = users.findById(id).orElseThrow();
            ids.put(u.login(), id);
            tokens.put(u.login(), jwt.issue(user).accessToken());
        }
        // a correctly shaped token signed with a DIFFERENT random secret: the backend must answer 401
        byte[] other = new byte[48];
        new SecureRandom().nextBytes(other);
        JwtEncoder wrongEncoder = new NimbusJwtEncoder(new ImmutableSecret<>(new SecretKeySpec(other, "HmacSHA256")));
        User auth = users.findById(ids.get("e2e-auth")).orElseThrow();
        String wrong = new JwtService(wrongEncoder, props).issue(auth).accessToken();
        return new Seeded(Map.copyOf(ids), Map.copyOf(tokens), wrong);
    }

    /** A 20-second token for {@link E2eFixtures#SHORT_TOKEN_USER}, signed by the application's own encoder. */
    static String shortLived(JwtEncoder appEncoder, JwtProperties props, UserRepository users, long userId) {
        JwtProperties shortProps = new JwtProperties(props.secret(), Duration.ofSeconds(20), props.issuer());
        return new JwtService(appEncoder, shortProps).issue(users.findById(userId).orElseThrow()).accessToken();
    }
}
