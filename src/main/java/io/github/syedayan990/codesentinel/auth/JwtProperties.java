package io.github.syedayan990.codesentinel.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;
import java.time.Duration;

@ConfigurationProperties(prefix = "app.jwt")
public record JwtProperties(String secret,
                            Duration expiry,
                            String issuer,
                            String audience) {

    /** The {@code aud} every CodeSentinel access token carries and the API requires. */
    public static final String DEFAULT_AUDIENCE = "codesentinel-api";

    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public JwtProperties {
        audience = audience == null || audience.isBlank() ? DEFAULT_AUDIENCE : audience.strip();
    }

    /** Without an explicit audience: {@link #DEFAULT_AUDIENCE}. */
    public JwtProperties(String secret, Duration expiry, String issuer) {
        this(secret, expiry, issuer, null);
    }
}