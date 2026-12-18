
package in.CodeSentinel.CodeSentinel_AI.rag.api;

public record UsageInfo(
        Integer promptTokens,
        Integer completionTokens,
        Integer totalTokens
) {
}
