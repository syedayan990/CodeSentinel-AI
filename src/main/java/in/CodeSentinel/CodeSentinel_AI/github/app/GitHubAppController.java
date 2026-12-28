package in.CodeSentinel.CodeSentinel_AI.github.app;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Phase O2: what the browser needs to know about GitHub access: the mode and, in App mode, where to install the App
 * (from configuration, never a hard-coded host). No secrets. Authenticated like every other {@code /api} route.
 */
@RestController
public class GitHubAppController {

    public record GitHubAppInfo(String authMode, String installUrl) {
    }

    private final GitHubAppInstallations installations;

    public GitHubAppController(GitHubAppInstallations installations) {
        this.installations = installations;
    }

    @GetMapping("/api/github/app")
    public GitHubAppInfo info() {
        return installations.appMode()
                ? new GitHubAppInfo("app", installations.installUrl())
                : new GitHubAppInfo("oauth", "");
    }
}
