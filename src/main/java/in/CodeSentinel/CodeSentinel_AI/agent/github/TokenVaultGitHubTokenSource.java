package in.CodeSentinel.CodeSentinel_AI.agent.github;

import in.CodeSentinel.CodeSentinel_AI.agent.AgentErrorCode;
import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.vault.TokenVault;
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

    public TokenVaultGitHubTokenSource(TokenVault vault) {
        this.vault = vault;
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
