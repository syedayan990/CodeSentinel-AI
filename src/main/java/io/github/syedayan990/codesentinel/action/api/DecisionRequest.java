package io.github.syedayan990.codesentinel.action.api;

import io.github.syedayan990.codesentinel.action.ApprovalDecision;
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
 * Approving a proposal flagged as risky also needs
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