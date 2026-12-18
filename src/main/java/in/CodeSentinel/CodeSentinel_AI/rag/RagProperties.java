
package in.CodeSentinel.CodeSentinel_AI.rag;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.rag")
public record RagProperties(
        int vectorTopK,
        int keywordTopK,
        int finalTopK,
        int rrfK,
        double maxDistance,
        int maxContextChars
) {
}
