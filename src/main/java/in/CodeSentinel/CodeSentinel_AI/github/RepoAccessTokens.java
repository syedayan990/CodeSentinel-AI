package in.CodeSentinel.CodeSentinel_AI.github;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.github.app.GitHubAppInstallations;
import in.CodeSentinel.CodeSentinel_AI.github.app.RepoPurpose;
import in.CodeSentinel.CodeSentinel_AI.user.User;
import in.CodeSentinel.CodeSentinel_AI.user.UserRepository;
import in.CodeSentinel.CodeSentinel_AI.vault.TokenVault;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Phase O2: the one place that decides which GitHub token a repository call uses.
 * <ul>
 *   <li>OAuth mode (default): the user's stored OAuth token, exactly as before Phase O
 *       ({@link TokenVault#getAccessToken}); {@code fullName} and {@code purpose} are not used.</li>
 *   <li>App mode: an installation token narrowed to that repository and to the purpose's permissions
 *       ({@link GitHubAppInstallations}), only when the App is installed on the user's own account.</li>
 * </ul>
 * Tokens are handed to the caller for one request; nothing here stores or logs them.
 */
@Component
public class RepoAccessTokens {

    private final TokenVault vault;
    private final GitHubAppInstallations app;
    private final UserRepository users;

    public RepoAccessTokens(TokenVault vault, GitHubAppInstallations app, UserRepository users) {
        this.vault = vault;
        this.app = app;
        this.users = users;
    }

    public boolean appMode() {
        return app != null && app.appMode();
    }

    public String token(long userId, String fullName, RepoPurpose purpose) {
        if (!appMode()) {
            return vault.getAccessToken(userId, TokenVault.GITHUB);
        }
        return app.token(fullName, login(userId), purpose);
    }

    /** App mode: revokes a single-use (write) token after its call. OAuth mode: nothing to do. */
    public void release(String token, RepoPurpose purpose) {
        if (appMode() && !purpose.cacheable()) {
            app.revoke(token);
        }
    }

    /** App mode: the repositories of the App installation on the user's own account. */
    public List<GitHubRepo> installedRepositories(long userId, int page) {
        return app.repositories(login(userId), page);
    }

    public String installUrl() {
        return app == null ? "" : app.installUrl();
    }

    private String login(long userId) {
        return users.findById(userId).map(User::getLogin).filter(l -> l != null && !l.isBlank())
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "GITHUB_REAUTH_REQUIRED",
                        "Your GitHub account is unknown. Please sign in with GitHub again."));
    }
}
