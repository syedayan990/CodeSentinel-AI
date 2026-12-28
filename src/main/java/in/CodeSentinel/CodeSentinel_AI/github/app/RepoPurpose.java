package in.CodeSentinel.CodeSentinel_AI.github.app;

import java.util.Map;

/**
 * Phase O2: what a GitHub call is for, and therefore the ONLY permissions its installation token asks for. In GitHub
 * App mode every token is narrowed to one repository and to the permissions below; nothing else is ever requested.
 * (In OAuth mode the purpose is ignored: the user's OAuth token is used, as before Phase O.)
 *
 * <p>The App's own permission list ({@code docs/github-app.md}) is the union of these: contents read, pull requests
 * read, issues write, metadata read. CodeSentinel never pushes code or opens pull requests, so it never needs
 * contents write.
 */
public enum RepoPurpose {

    /** Indexing, webhook re-index, chat retrieval context: repository metadata, trees, blobs, commits, compare. */
    CONTENTS_READ(Map.of("contents", "read", "metadata", "read"), true),

    /** The review agent reads a pull request: its metadata, changed files, diff and file contents at a ref. */
    PULL_REQUEST_READ(Map.of("pull_requests", "read", "contents", "read", "metadata", "read"), true),

    /** The action client checks for an already-posted proposal (issues and issue comments, by marker). */
    ISSUES_READ(Map.of("issues", "read", "metadata", "read"), true),

    /**
     * Posting an APPROVED proposal: create an issue, or comment on a pull request (an issue comment). Minted for that
     * one call, never cached, and revoked right after it.
     */
    ISSUES_WRITE(Map.of("issues", "write", "metadata", "read"), false);

    private final Map<String, String> permissions;
    private final boolean cacheable;

    RepoPurpose(Map<String, String> permissions, boolean cacheable) {
        this.permissions = Map.copyOf(permissions);
        this.cacheable = cacheable;
    }

    /** The {@code permissions} object of the access-token request. */
    public Map<String, String> permissions() {
        return permissions;
    }

    /** Read tokens are reused until shortly before they expire; write tokens are single-use. */
    public boolean cacheable() {
        return cacheable;
    }
}
