package in.CodeSentinel.CodeSentinel_AI.action.api;

import in.CodeSentinel.CodeSentinel_AI.action.ApprovalDecision;
import jakarta.validation.constraints.NotNull;

/**
 * Request body for POST /api/approvals/{id}.
 * <p>
 * Accepted values:
 * {
 * "decision": "APPROVE"
 * }
 * <p>
 * or
 * <p>
 * {
 * "decision": "REJECT"
 * }
 * <p>
 * Part 9: approving a proposal flagged as risky also needs
 * {
 * "decision": "APPROVE",
 * "acknowledgeRisks": true
 * }
 * <p>
 * acknowledgeRisks is optional; absent, null or false all mean "not acknowledged".
 */
public record DecisionRequest(

        @NotNull
        ApprovalDecision decision,

        Boolean acknowledgeRisks

) {

    /**
     * True only for an explicit {@code "acknowledgeRisks": true}.
     */
    public boolean acknowledged() {
        return Boolean.TRUE.equals(acknowledgeRisks);
    }
}