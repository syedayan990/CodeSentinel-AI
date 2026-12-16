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

    public IssuedToken issue(User user) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(props.issuer())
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