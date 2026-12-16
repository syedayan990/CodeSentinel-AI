package in.CodeSentinel.CodeSentinel_AI.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;
import java.time.Duration;

@ConfigurationProperties(prefix = "app.jwt")
public record JwtProperties(String secret,
                            Duration expiry,
                            String issuer) {
}