package io.github.syedayan990.codesentinel.agent.github;

import io.github.syedayan990.codesentinel.agent.AgentErrorCode;
import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.vault.TokenVault;
import org.springframework.stereotype.Component;

/**
 * {@link GitHubTokenSource} over the existing {@link TokenVault} (unchanged): the same decryption path the
 * indexing GitHub client uses ({@code getAccessToken(userId, TokenVault.GITHUB)}). The vault's
 * GITHUB_REAUTH_REQUIRED failure (no token, expired, undecryptable) becomes a code-only exception, so no
 * vault message reaches the agent.
 *
 * <p>Note: a Java String cannot be wiped, so the token stays in memory until garbage-collected; this
 * adapter only guarantees it is not stored, returned or logged here.
 */
@Component
public class TokenVaultGitHubTokenSource implements GitHubTokenSource {

    private final TokenVault vault;
    /** Null = OAuth only (tests). */
    private final io.github.syedayan990.codesentinel.github.RepoAccessTokens repoTokens;

    public TokenVaultGitHubTokenSource(TokenVault vault) {
        this(vault, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TokenVaultGitHubTokenSource(TokenVault vault, io.github.syedayan990.codesentinel.github.RepoAccessTokens repoTokens) {
        this.vault = vault;
        this.repoTokens = repoTokens;
    }

    /**
     * In GitHub App mode a narrowed installation token (released, i.e. revoked, right after a write);
     * otherwise exactly {@link #withToken}. GitHub App failures become code-only exceptions.
     */
    @Override
    public <T> T withRepoToken(long userId, String fullName, io.github.syedayan990.codesentinel.github.app.RepoPurpose purpose, TokenCallback<T> callback) {
        if (repoTokens == null || !repoTokens.appMode()) {
            return withToken(userId, callback);
        }
        String token;
        try {
            token = repoTokens.token(userId, fullName, purpose);
        } catch (ApiException e) {
            throw new GitHubPrException(switch (e.getCode()) {
                case "GITHUB_APP_NOT_INSTALLED" -> AgentErrorCode.GITHUB_APP_NOT_INSTALLED;
                case "GITHUB_REAUTH_REQUIRED" -> AgentErrorCode.GITHUB_REAUTH_REQUIRED;
                case "GITHUB_RATE_LIMITED" -> AgentErrorCode.GITHUB_RATE_LIMITED;
                case "GITHUB_APP_PERMISSION_MISSING", "INVALID_REPOSITORY" -> AgentErrorCode.GITHUB_ACCESS_DENIED;
                default -> AgentErrorCode.GITHUB_UNAVAILABLE;
            });
        }
        try {
            return callback.apply(token);
        } finally {
            repoTokens.release(token, purpose);
        }
    }

    @Override
    public <T> T withToken(long userId, TokenCallback<T> callback) {
        String token;
        try {
            token = vault.getAccessToken(userId, TokenVault.GITHUB);
        } catch (ApiException e) {
            throw new GitHubPrException(AgentErrorCode.GITHUB_REAUTH_REQUIRED);
        } catch (IllegalArgumentException e) {
            throw new GitHubPrException(AgentErrorCode.TOOL_FAILED);
        }
        if (token == null || token.isBlank()) {
            throw new GitHubPrException(AgentErrorCode.GITHUB_REAUTH_REQUIRED);
        }
        return callback.apply(token);
    }
}
