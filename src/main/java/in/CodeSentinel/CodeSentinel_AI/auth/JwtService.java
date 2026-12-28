package in.CodeSentinel.CodeSentinel_AI.auth;

import in.CodeSentinel.CodeSentinel_AI.user.User;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class JwtService {

    private final JwtEncoder encoder;
    private final JwtProperties props;

    public JwtService(JwtEncoder encoder, JwtProperties props) {
        this.encoder = encoder;
        this.props = props;
    }

    /** Name of the claim that carries the sign-in session (refresh-token family) of an access token. */
    public static final String SESSION_CLAIM = "sid";

    /** An access token without a sign-in session (E2E harness, ITs). It cannot be revoked by a logout. */
    public IssuedToken issue(User user) {
        return issue(user, null);
    }

    /**
     * Phase K: an access token of the sign-in session {@code sessionId} (the refresh-token family). It carries
     * {@code aud} and {@code iss}, which the API requires, and {@code sid}, by which a logout revokes it.
     */
    public IssuedToken issue(User user, UUID sessionId) {
        Instant now = Instant.now();
        JwtClaimsSet.Builder builder = JwtClaimsSet.builder();
        if (sessionId != null) {
            builder.claim(SESSION_CLAIM, sessionId.toString());
        }
        JwtClaimsSet claims = builder
                .issuer(props.issuer())
                .audience(List.of(props.audience()))
                .subject(String.valueOf(user.getId()))
                .issuedAt(now)
                .expiresAt(now.plus(props.expiry()))
                .id(UUID.randomUUID().toString())
                .claim("login", user.getLogin())
                .claim("roles", List.of(user.getRole().name()))
                .build();

        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        String token = encoder.encode
                (JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new IssuedToken
                (token, "Bearer", props.expiry().toSeconds());
    }

    public record IssuedToken
            (String accessToken, String tokenType, long expiresIn) {
    }
}