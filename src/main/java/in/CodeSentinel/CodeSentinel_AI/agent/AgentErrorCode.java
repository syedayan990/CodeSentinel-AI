
package in.CodeSentinel.CodeSentinel_AI.agent;

/**
 * The only error codes that may be persisted in {@code agent_runs.error_code},
 * {@code agent_steps.error_code}, or shown to the model.
 *
 * Raw exception messages, class names and provider responses are never used.
 * Every name fits the VARCHAR(60) columns.
 */
public enum AgentErrorCode {

    INVALID_PATH,
    INVALID_QUERY,
    INVALID_LINE_RANGE,
    INVALID_REPOSITORY,
    WRONG_PR,
    NOT_FOUND,
    FILE_TOO_LARGE,
    BINARY_FILE,
    GITHUB_ACCESS_DENIED,
    GITHUB_REAUTH_REQUIRED,
    /** Phase O2 (GitHub App mode): the App is not installed for this repository on the user's own account. */
    GITHUB_APP_NOT_INSTALLED,
    GITHUB_RATE_LIMITED,
    GITHUB_UNAVAILABLE,
    PR_CHANGED_DURING_REVIEW,
    INDEX_NOT_READY,
    INDEX_NOT_AT_PR_BASE,
    STEP_LIMIT,
    OUTPUT_BUDGET_EXHAUSTED,
    TOOL_FAILED,

    /** The worker queue was full when the run was submitted; the run never started. */
    AGENT_BUSY,

    /** The run waited in QUEUED longer than allowed without any worker claiming it. */
    QUEUE_TIMEOUT,

    /** The application shut down while the run was executing. */
    AGENT_SHUTDOWN,

    /** The owning worker stopped renewing its lease; recovered by another worker. */
    WORKER_LOST,

    MODEL_FAILED,
    INVALID_MODEL_OUTPUT,
    TOKEN_BUDGET_EXHAUSTED,

    /** The review finished but could not cover the whole PR (file list or diff incomplete). */
    COVERAGE_INCOMPLETE,

    INTERNAL_ERROR,

    /** Part 10: the owner's shared daily token budget could not cover the next model call (run BUDGET_EXCEEDED). */
    DAILY_TOKEN_BUDGET_EXHAUSTED,

    /** Part 10: the shared budget store was unavailable, so no further model call was made (fail closed). */
    TOKEN_BUDGET_UNAVAILABLE,

    /**
     * Part 10: an ACTION run's token_budget is not exactly its source review's (inheritance broken), so the run
     * failed closed before any model call instead of falling back to the configured default.
     */
    TOKEN_BUDGET_NOT_INHERITED,

    // ---- Action runs (Part 8) ----

    /** Proposed issue title is blank, multi-line or too long. */
    INVALID_TITLE,

    /** Proposed body is blank or too long. */
    INVALID_BODY,

    /** Proposed title or body looks like it contains a credential. */
    SECRET_IN_CONTENT,

    /** The run already proposed its one action. */
    ACTION_ALREADY_PROPOSED,

    /** The model finished without proposing an action. */
    NO_ACTION_PROPOSED,

    /** A human rejected the proposed action. */
    REJECTED_BY_USER,

    /** Phase K: the user cancelled the run (POST /api/agent-runs/{id}/cancel). */
    CANCELLED_BY_USER,

    /** Nobody decided before the approval expired. */
    APPROVAL_EXPIRED,

    /** The approved action could not be posted to GitHub. */
    ACTION_FAILED,

    // ---- Guardrails (Part 9) ----

    /** Proposed title or body contains invisible Unicode (tag characters, bidi controls, zero-width). */
    HIDDEN_TEXT_IN_CONTENT
}
