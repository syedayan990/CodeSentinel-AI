package io.github.syedayan990.codesentinel.rag.trace;

import java.util.Objects;

/**
 * Token usage of one logical provider call. Counts are nullable: null means UNKNOWN,
 * never zero. Only {@link UsageStatus#REPORTED} records carry counts.
 */
public record UsageRecord(
        Integer inputTokens,
        Integer outputTokens,
        Integer cachedInputTokens,
        Integer reasoningTokens,
        UsageStatus status
) {
    public UsageRecord {
        Objects.requireNonNull(status, "status");
        if (status != UsageStatus.REPORTED
                && (inputTokens != null || outputTokens != null || cachedInputTokens != null || reasoningTokens != null)) {
            throw new IllegalArgumentException("Only REPORTED usage may carry token counts");
        }
        requireNonNegative(inputTokens, "inputTokens");
        requireNonNegative(outputTokens, "outputTokens");
        requireNonNegative(cachedInputTokens, "cachedInputTokens");
        requireNonNegative(reasoningTokens, "reasoningTokens");
    }

    public static UsageRecord missing() { return new UsageRecord(null, null, null, null, UsageStatus.MISSING); }

    public static UsageRecord emptyUsage() { return new UsageRecord(null, null, null, null, UsageStatus.EMPTY_USAGE); }

    public static UsageRecord notApplicable() { return new UsageRecord(null, null, null, null, UsageStatus.NOT_APPLICABLE); }

    /** Chat usage. Input and output are required; cached and reasoning may stay unknown (null). */
    public static UsageRecord chat(Integer input, Integer output, Integer cachedInput, Integer reasoning) {
        if (input == null || output == null) {
            return missing();
        }
        if (input == 0 && output == 0) {
            return emptyUsage();
        }
        return new UsageRecord(input, output, cachedInput, reasoning, UsageStatus.REPORTED);
    }

    /** Embedding usage. Only input tokens exist for embeddings; output is recorded as 0 by definition. */
    public static UsageRecord embedding(Integer input) {
        if (input == null) {
            return missing();
        }
        if (input == 0) {
            return emptyUsage();
        }
        return new UsageRecord(input, 0, null, null, UsageStatus.REPORTED);
    }

    private static void requireNonNegative(Integer v, String name) {
        if (v != null && v < 0) {
            throw new IllegalArgumentException(name + " must be >= 0");
        }
    }
}
