package in.CodeSentinel.CodeSentinel_AI.action;

/**
 * Stable error codes stored in outbox.last_error_code and audit details.
 * <p>
 * Never store raw exception messages, GitHub response bodies or headers.
 * Every enum name fits VARCHAR(60).
 */
public enum ActionErrorCode {

    GITHUB_REAUTH_REQUIRED,
    /** Phase O2 (GitHub App mode): the App is not installed for this repository on the user's own account. */
    GITHUB_APP_NOT_INSTALLED,
    GITHUB_ACCESS_DENIED,
    GITHUB_RATE_LIMITED,
    GITHUB_UNAVAILABLE,
    GITHUB_NOT_FOUND,

    /**
     * HTTP 410: Issues are disabled for the repository.
     */
    ISSUES_DISABLED,

    /**
     * HTTP 422: GitHub rejected the payload.
     */
    GITHUB_VALIDATION_FAILED,

    GITHUB_UNEXPECTED_RESPONSE,

    /**
     * Stored payload no longer matches the approved hash.
     */
    PAYLOAD_HASH_MISMATCH,

    APPROVAL_NOT_APPROVED,
    MAX_ATTEMPTS,
    INTERNAL_ERROR
}