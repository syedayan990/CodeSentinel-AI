
package in.CodeSentinel.CodeSentinel_AI.indexing;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * @param includeTests index test sources ({@code src/test/**}, {@code **}{@code /test/**}) too; default false
 *                     (see {@link IndexableFiles})
 */
@ConfigurationProperties(prefix = "app.indexing")
public record IndexingProperties(
        String queueKey,
        int maxFiles,
        long maxFileBytes,
        int embedBatchSize,
        long debugDelayMs,
        boolean includeTests
) {

    @ConstructorBinding
    public IndexingProperties {
    }

    /** Without {@code include-tests} (tests and older callers): test sources are excluded. */
    public IndexingProperties(String queueKey, int maxFiles, long maxFileBytes, int embedBatchSize, long debugDelayMs) {
        this(queueKey, maxFiles, maxFileBytes, embedBatchSize, debugDelayMs, false);
    }
}
