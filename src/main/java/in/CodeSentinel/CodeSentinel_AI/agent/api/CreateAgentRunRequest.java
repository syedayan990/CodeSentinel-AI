package in.CodeSentinel.CodeSentinel_AI.agent.api;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/agent/runs}. There is deliberately no user id: identity comes from the JWT.
 * {@code maxSteps} is bounded by the absolute limit here and by the configured {@code hardMaxSteps} in the
 * service; {@code prNumber} may be omitted when the goal names exactly one PR.
 *
 * <p>Part 10: {@code maxTokens} is an optional token budget for this run only: at least 8,000
 * ({@code TokenBudget.MIN_RUN_BUDGET}, the measured minimum for one accepted first call) and at most the
 * configured {@code app.agent.max-total-tokens} (checked by the service). Omitted = the configured budget.
 */
public record CreateAgentRunRequest(
        @NotNull @Positive Long repoId,
        @NotBlank @Size(max = 500) String goal,
        @Positive @Max(999_999_999) Integer prNumber,
        @Min(1) @Max(15) Integer maxSteps,
        @Min(8_000) @Max(1_000_000) Integer maxTokens
) {

    /** Pre-Part-10 shape (no run budget). */
    public CreateAgentRunRequest(Long repoId, String goal, Integer prNumber, Integer maxSteps) {
        this(repoId, goal, prNumber, maxSteps, null);
    }
}
