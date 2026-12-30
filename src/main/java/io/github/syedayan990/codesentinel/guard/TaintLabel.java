package io.github.syedayan990.codesentinel.guard;

/**
 * What untrusted content a run has seen. Values match {@code chk_agent_runs_taint_labels} and
 * {@code chk_approvals_taint_labels} in V8.
 */
public enum TaintLabel {
    /**
     * Repository text (diff, file, search result or findings derived from them) reached the model.
     */
    UNTRUSTED_REPO_CONTENT,
    /**
     * That text contained something that looks like instructions to the model.
     */
    INJECTION_SUSPECTED,
    /**
     * A credential in that text was masked before the model saw it.
     */
    SECRET_MASKED,
    /**
     * Invisible Unicode (tag characters, bidi controls, zero-width) was removed from it.
     */
    HIDDEN_TEXT
}