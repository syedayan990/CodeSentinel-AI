package io.github.syedayan990.codesentinel.agent;

import java.util.Objects;

/**
 * Invalid tool or agent input. Carries only a stable {@link AgentErrorCode}: the message is the code name,
 * and the offending input and any underlying exception are never attached, so neither can reach logs,
 * the database or the model.
 */
public final class ToolInputException extends RuntimeException {

    private final AgentErrorCode code;

    public ToolInputException(AgentErrorCode code) {
        super(Objects.requireNonNull(code, "code").name(), null, false, false);
        this.code = code;
    }

    public AgentErrorCode code() {
        return code;
    }
}
