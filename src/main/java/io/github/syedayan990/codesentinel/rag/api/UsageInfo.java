
package io.github.syedayan990.codesentinel.rag.api;

public record UsageInfo(
        Integer promptTokens,
        Integer completionTokens,
        Integer totalTokens
) {
}
