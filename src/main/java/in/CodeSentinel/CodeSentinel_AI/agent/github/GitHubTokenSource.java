package in.CodeSentinel.CodeSentinel_AI.agent.github;

/**
 * Scoped access to a user's GitHub token: the token is handed only to the callback that makes one HTTP
 * request and is never returned to the caller. Callers must not store, log or return it.
 */
public interface GitHubTokenSource {

    @FunctionalInterface
    interface TokenCallback<T> {
        T apply(String token);
    }

    /**
     * Runs {@code callback} with the user's decrypted GitHub token.
     *
     * @throws GitHubPrException with GITHUB_REAUTH_REQUIRED when no usable token is stored
     */
    <T> T withToken(long userId, TokenCallback<T> callback);

    /**
     * Phase O2: as {@link #withToken}, for a call on one repository with a known purpose. In GitHub App mode the
     * token is an installation token narrowed to that repository and purpose; by default (and in OAuth mode) it is
     * exactly {@link #withToken}.
     */
    default <T> T withRepoToken(long userId, String fullName, in.CodeSentinel.CodeSentinel_AI.github.app.RepoPurpose purpose, TokenCallback<T> callback) {
        return withToken(userId, callback);
    }
}
