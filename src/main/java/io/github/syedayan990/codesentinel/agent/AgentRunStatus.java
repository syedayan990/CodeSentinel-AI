
package io.github.syedayan990.codesentinel.agent;

/**
 * Lifecycle of an agent run.
 *
 * <p>Values must match the {@code chk_agent_runs_status} constraint:
 * V5 defines the original statuses and V7 adds the approval-related statuses.
 *
 * <p>Review run lifecycle:
 * QUEUED -> RUNNING -> COMPLETED | INCOMPLETE | STEP_LIMIT_REACHED
 *                         | BUDGET_EXCEEDED | FAILED
 *
 * <p>Action run lifecycle:
 * QUEUED -> RUNNING -> WAITING_APPROVAL -> EXECUTING
 *                                      -> CANCELLED
 *
 * <p>WAITING_APPROVAL and EXECUTING are non-terminal because the approval
 * workflow can still change their state.
 */
public enum AgentRunStatus {

    QUEUED,
    RUNNING,
    COMPLETED,

    /** Review finished without covering the entire PR. */
    INCOMPLETE,

    STEP_LIMIT_REACHED,
    BUDGET_EXCEEDED,
    FAILED,

    /** Action proposal is waiting for a human decision. */
    WAITING_APPROVAL,

    /** Action was approved and is being executed by the outbox worker. */
    EXECUTING,

    /** Action was rejected or expired; nothing was posted to GitHub. */
    CANCELLED;

    /**
     * Returns true when this run has reached a final state.
     *
     * <p>Only QUEUED, RUNNING, WAITING_APPROVAL and EXECUTING
     * are non-terminal states.
     *
     * @return true if the run is in a terminal state
     */
    public boolean terminal() {
        return switch (this) {
            case QUEUED, RUNNING, WAITING_APPROVAL, EXECUTING -> false;

            case COMPLETED,
                 INCOMPLETE,
                 STEP_LIMIT_REACHED,
                 BUDGET_EXCEEDED,
                 FAILED,
                 CANCELLED -> true;
        };
    }
}
