package io.github.syedayan990.codesentinel.rag.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Per-user limit for POST /api/chat: at most {@code maxRequests} per fixed {@code window}.
 * Unset values fall back to the defaults; explicit invalid values (including
 * {@code max-requests: 0}) fail application startup instead of being silently replaced.
 */
@ConfigurationProperties(prefix = "app.rate-limit.chat")
public record ChatRateLimitProperties(
        Integer maxRequests,
        Duration window
) {

    public static final int DEFAULT_MAX_REQUESTS = 20;
    public static final Duration DEFAULT_WINDOW = Duration.ofMinutes(1);

    public ChatRateLimitProperties {
        if (maxRequests == null) {
            maxRequests = DEFAULT_MAX_REQUESTS;
        }
        if (window == null) {
            window = DEFAULT_WINDOW;
        }
        if (maxRequests < 1) {
            throw new IllegalArgumentException("app.rate-limit.chat.max-requests must be at least 1.");
        }
        if (window.toMillis() < 1000) {
            throw new IllegalArgumentException("app.rate-limit.chat.window must be at least 1 second.");
        }
    }
}
