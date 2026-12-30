package io.github.syedayan990.codesentinel.agent;

/**
 * Lifecycle of one tool execution, matching {@code chk_agent_steps_status} in V5:
 * a row is inserted as {@link #STARTED} before the tool runs and the SAME row is then updated to exactly one
 * terminal status. {@link #INTERRUPTED} is reserved for a later recovery design.
 */
public enum AgentStepStatus {
    STARTED,
    OK,
    ERROR,
    REJECTED,
    INTERRUPTED;

    public boolean terminal() {
        return this != STARTED;
    }
}
