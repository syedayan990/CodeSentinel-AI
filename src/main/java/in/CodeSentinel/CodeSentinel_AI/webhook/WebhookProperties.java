package in.CodeSentinel.CodeSentinel_AI.webhook;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Part 11 GitHub webhook settings ({@code app.webhook.*}).
 *
 * @param secret                the secret configured on the GitHub webhook (env {@code GITHUB_WEBHOOK_SECRET});
 *                              blank = the endpoint refuses every delivery with 503
 * @param maxPayloadBytes       larger bodies are refused with 413 before the signature is computed
 * @param deferredRetryInterval how often pushes that arrived while an index job was active are retried
 * @param retention             delivery rows older than this are deleted
 */
@ConfigurationProperties(prefix = "app.webhook")
public record WebhookProperties(
        String secret,
        Integer maxPayloadBytes,
        Duration deferredRetryInterval,
        Duration retention
) {

    /**
     * Shortest secret accepted: a guessable secret makes the signature worthless.
     */
    static final int MIN_SECRET_LENGTH = 16;

    public WebhookProperties {
        secret = secret == null ? "" : secret.strip();
        maxPayloadBytes = maxPayloadBytes == null ? 10_000_000 : maxPayloadBytes;
        deferredRetryInterval = deferredRetryInterval == null ? Duration.ofSeconds(30) : deferredRetryInterval;
        retention = retention == null ? Duration.ofDays(30) : retention;
        if (!secret.isEmpty() && secret.length() < MIN_SECRET_LENGTH) {
            throw new IllegalArgumentException(
                    "app.webhook.secret must be at least " + MIN_SECRET_LENGTH + " characters.");
        }
        if (maxPayloadBytes < 1024 || maxPayloadBytes > 26_214_400) {
            throw new IllegalArgumentException("app.webhook.max-payload-bytes must be between 1 KiB and 25 MiB.");
        }
        if (deferredRetryInterval.toSeconds() < 1) {
            throw new IllegalArgumentException("app.webhook.deferred-retry-interval must be at least 1 second.");
        }
        if (retention.toHours() < 1) {
            throw new IllegalArgumentException("app.webhook.retention must be at least 1 hour.");
        }
    }

    public boolean configured() {
        return !secret.isEmpty();
    }
}