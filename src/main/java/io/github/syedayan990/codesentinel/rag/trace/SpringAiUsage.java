package io.github.syedayan990.codesentinel.rag.trace;

import com.openai.models.completions.CompletionUsage;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.metadata.Usage;

/**
 * Maps Spring AI 2.1.0 usage objects to {@link UsageRecord}. Only called when a recording
 * trace is active.
 *
 * <p>Verified against spring-ai-openai 2.1.0 / openai-java-core 4.101.0:
 * <ul>
 *   <li>blocking chat: {@code DefaultUsage(prompt, completion, total, CompletionUsage, cacheRead, null)},
 *       or {@link EmptyUsage} when the response had no usage;</li>
 *   <li>streaming chat: every chunk without usage carries an all-zero DefaultUsage (the SDK
 *       chunk merger substitutes {@code CompletionUsage(0,0,0)}); only the final usage chunk
 *       carries real counts;</li>
 *   <li>embedding: {@code DefaultUsage(promptTokens, 0, totalTokens, nativeUsage)}.</li>
 * </ul>
 * Rules: null usage → MISSING; EmptyUsage or all-zero → EMPTY_USAGE; a missing cached count
 * stays null (UNKNOWN), never 0.
 */
public final class SpringAiUsage {

    private SpringAiUsage() {
    }

    public static UsageRecord chat(Usage u) {
        if (u == null) {
            return UsageRecord.missing();
        }
        if (u instanceof EmptyUsage) {
            return UsageRecord.emptyUsage();
        }
        Integer cached = toInt(u.getCacheReadInputTokens());
        Integer reasoning = null;
        if (u.getNativeUsage() instanceof CompletionUsage cu) {
            reasoning = cu.completionTokensDetails()
                    .flatMap(CompletionUsage.CompletionTokensDetails::reasoningTokens)
                    .map(SpringAiUsage::toInt)
                    .orElse(null);
            if (cached == null) {
                cached = cu.promptTokensDetails()
                        .flatMap(CompletionUsage.PromptTokensDetails::cachedTokens)
                        .map(SpringAiUsage::toInt)
                        .orElse(null);
            }
        }
        return UsageRecord.chat(u.getPromptTokens(), u.getCompletionTokens(), cached, reasoning);
    }

    public static UsageRecord embedding(Usage u) {
        if (u == null) {
            return UsageRecord.missing();
        }
        if (u instanceof EmptyUsage) {
            return UsageRecord.emptyUsage();
        }
        return UsageRecord.embedding(u.getPromptTokens());
    }

    private static Integer toInt(Long n) {
        return n == null ? null : Math.toIntExact(n);
    }
}
