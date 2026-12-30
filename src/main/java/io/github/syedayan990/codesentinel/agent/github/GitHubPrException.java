package io.github.syedayan990.codesentinel.agent.github;

import io.github.syedayan990.codesentinel.agent.AgentErrorCode;

import java.util.Objects;

/**
 * A GitHub failure reduced to a stable {@link AgentErrorCode}. The message is the code name; no cause is
 * attached, because HTTP client exceptions can carry response bodies, URLs and headers.
 */
public final class GitHubPrException extends RuntimeException {

    private final AgentErrorCode code;

    public GitHubPrException(AgentErrorCode code) {
        super(Objects.requireNonNull(code, "code").name(), null, false, false);
        this.code = code;
    }

    public AgentErrorCode code() {
        return code;
    }
}
