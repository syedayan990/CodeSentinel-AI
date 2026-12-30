package io.github.syedayan990.codesentinel.agent.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Request body for:
 * POST /api/agent/runs/{id}/actions
 * <p>
 * Example:
 * {
 * "goal": "is bug ka issue banao"
 * }
 */
public record CreateActionRunRequest(

        @NotBlank
        @Size(max = 500)
        String goal

) {
}