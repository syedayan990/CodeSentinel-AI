
package io.github.syedayan990.codesentinel.github;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/github")
public class GitHubController {

    private final GitHubClient gitHubClient;

    public GitHubController(GitHubClient gitHubClient) {
        this.gitHubClient = gitHubClient;
    }

    @GetMapping("/repos")
    public List<GitHubRepo> myGitHubRepos(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue = "1") int page
    ) {
        Long userId = Long.valueOf(jwt.getSubject());

        return gitHubClient.listMyRepos(userId, page);
    }

    /** Whether private repositories are included in the list above (no GitHub call; reads the stored scopes). */
    @GetMapping("/access")
    public GitHubAccessResponse myGitHubAccess(@AuthenticationPrincipal Jwt jwt) {
        Long userId = Long.valueOf(jwt.getSubject());
        return new GitHubAccessResponse(gitHubClient.canReadPrivateRepos(userId));
    }
}
