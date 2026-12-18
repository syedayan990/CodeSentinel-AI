
package in.CodeSentinel.CodeSentinel_AI.indexing;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.indexing")
public record IndexingProperties(
        String queueKey,
        int maxFiles,
        long maxFileBytes,
        int embedBatchSize,
        long debugDelayMs
) {
}
