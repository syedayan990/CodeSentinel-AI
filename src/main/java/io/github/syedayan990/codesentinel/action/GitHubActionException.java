package io.github.syedayan990.codesentinel.action;

import java.util.Objects;

/**
 * Represents a GitHub write failure using a stable error code
 * and retryability flag.
 * <p>
 * No original exception cause is attached because HTTP client
 * exceptions may contain sensitive response bodies, URLs or headers.
 */
public final class GitHubActionException extends RuntimeException {

    private final ActionErrorCode code;
    private final boolean retryable;

    public GitHubActionException(ActionErrorCode code, boolean retryable) {
        super(
                Objects.requireNonNull(code, "code").name(),
                null,
                false,
                false
        );

        this.code = code;
        this.retryable = retryable;
    }

    public ActionErrorCode code() {
        return code;
    }

    public boolean retryable() {
        return retryable;
    }
}