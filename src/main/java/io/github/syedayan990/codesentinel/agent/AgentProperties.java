package io.github.syedayan990.codesentinel.agent;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Limits for agent runs ({@code app.agent.*}).
 *
 * <p>Steps:
 * <ul>
 *   <li>{@code defaultMaxSteps}: steps a run may take when the request names no limit.</li>
 *   <li>{@code hardMaxSteps}: the most steps any run may take; never above {@link #ABSOLUTE_MAX_STEPS}.</li>
 * </ul>
 *
 * <p>Tokens: {@code maxTotalTokens} is the budget for one run; {@code maxInputTokensPerCall} and
 * {@code maxOutputTokensPerCall} bound a single model call, and together they must fit in the
 * run budget. This class only holds the limits; reserving and settling tokens (including calls
 * whose usage is unknown) belongs to the agent budget component.
 *
 * <p>Tool output: {@code maxDiffChars}, {@code maxFileLines}, {@code maxFileOutputChars},
 * {@code maxSearchResults}, {@code maxPrFiles} and {@code maxTotalToolOutputChars}.
 *
 * <p>Unset values fall back to the defaults; explicit invalid values fail application startup
 * instead of being silently replaced or clamped. Registered by {@code @ConfigurationPropertiesScan}
 * on the application class.
 */
@ConfigurationProperties(prefix = "app.agent")
public record AgentProperties(
        Integer defaultMaxSteps,
        Integer hardMaxSteps,
        Integer maxTotalTokens,
        Integer maxInputTokensPerCall,
        Integer maxOutputTokensPerCall,
        Integer maxDiffChars,
        Integer maxFileLines,
        Integer maxFileOutputChars,
        Integer maxSearchResults,
        Integer maxPrFiles,
        Integer maxTotalToolOutputChars
) {

    /** No configuration may allow more steps than this. */
    public static final int ABSOLUTE_MAX_STEPS = 15;

    public static final int DEFAULT_DEFAULT_MAX_STEPS = 8;
    public static final int DEFAULT_HARD_MAX_STEPS = 15;
    public static final int DEFAULT_MAX_TOTAL_TOKENS = 60_000;
    public static final int DEFAULT_MAX_INPUT_TOKENS_PER_CALL = 20_000;
    public static final int DEFAULT_MAX_OUTPUT_TOKENS_PER_CALL = 1_000;
    public static final int DEFAULT_MAX_DIFF_CHARS = 60_000;
    public static final int DEFAULT_MAX_FILE_LINES = 300;
    public static final int DEFAULT_MAX_FILE_OUTPUT_CHARS = 30_000;
    public static final int DEFAULT_MAX_SEARCH_RESULTS = 8;
    public static final int DEFAULT_MAX_PR_FILES = 300;
    public static final int DEFAULT_MAX_TOTAL_TOOL_OUTPUT_CHARS = 120_000;

    private static final String P = "app.agent.";

    public AgentProperties {
        defaultMaxSteps = positive("default-max-steps", defaultMaxSteps, DEFAULT_DEFAULT_MAX_STEPS);
        hardMaxSteps = positive("hard-max-steps", hardMaxSteps, DEFAULT_HARD_MAX_STEPS);
        maxTotalTokens = positive("max-total-tokens", maxTotalTokens, DEFAULT_MAX_TOTAL_TOKENS);
        maxInputTokensPerCall = positive("max-input-tokens-per-call", maxInputTokensPerCall,
                DEFAULT_MAX_INPUT_TOKENS_PER_CALL);
        maxOutputTokensPerCall = positive("max-output-tokens-per-call", maxOutputTokensPerCall,
                DEFAULT_MAX_OUTPUT_TOKENS_PER_CALL);
        maxDiffChars = positive("max-diff-chars", maxDiffChars, DEFAULT_MAX_DIFF_CHARS);
        maxFileLines = positive("max-file-lines", maxFileLines, DEFAULT_MAX_FILE_LINES);
        maxFileOutputChars = positive("max-file-output-chars", maxFileOutputChars, DEFAULT_MAX_FILE_OUTPUT_CHARS);
        maxSearchResults = positive("max-search-results", maxSearchResults, DEFAULT_MAX_SEARCH_RESULTS);
        maxPrFiles = positive("max-pr-files", maxPrFiles, DEFAULT_MAX_PR_FILES);
        maxTotalToolOutputChars = positive("max-total-tool-output-chars", maxTotalToolOutputChars,
                DEFAULT_MAX_TOTAL_TOOL_OUTPUT_CHARS);

        if (hardMaxSteps > ABSOLUTE_MAX_STEPS) {
            throw new IllegalArgumentException(P + "hard-max-steps must not exceed " + ABSOLUTE_MAX_STEPS
                    + " (was " + hardMaxSteps + ").");
        }
        if (defaultMaxSteps > hardMaxSteps) {
            throw new IllegalArgumentException(P + "default-max-steps (" + defaultMaxSteps
                    + ") must not exceed " + P + "hard-max-steps (" + hardMaxSteps + ").");
        }
        if (maxInputTokensPerCall > maxTotalTokens) {
            throw new IllegalArgumentException(P + "max-input-tokens-per-call (" + maxInputTokensPerCall
                    + ") must not exceed " + P + "max-total-tokens (" + maxTotalTokens + ").");
        }
        if (maxOutputTokensPerCall > maxTotalTokens) {
            throw new IllegalArgumentException(P + "max-output-tokens-per-call (" + maxOutputTokensPerCall
                    + ") must not exceed " + P + "max-total-tokens (" + maxTotalTokens + ").");
        }
        // long arithmetic: two large ints must not overflow into a passing check
        if ((long) maxInputTokensPerCall + maxOutputTokensPerCall > maxTotalTokens) {
            throw new IllegalArgumentException(P + "max-input-tokens-per-call + " + P
                    + "max-output-tokens-per-call (" + ((long) maxInputTokensPerCall + maxOutputTokensPerCall)
                    + ") must not exceed " + P + "max-total-tokens (" + maxTotalTokens + ").");
        }
    }

    /** All defaults; used where no configuration binding is available. */
    public static AgentProperties defaults() {
        return new AgentProperties(null, null, null, null, null, null, null, null, null, null, null);
    }

    private static int positive(String name, Integer value, int defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value < 1) {
            throw new IllegalArgumentException(P + name + " must be greater than zero (was " + value + ").");
        }
        return value;
    }
}
