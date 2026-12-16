
package in.CodeSentinel.CodeSentinel_AI.repos;

import jakarta.validation.Valid;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.List;

@RestController
@RequestMapping("/api/repos")
public class RepoController {

    private final RepoService repoService;

    public RepoController(RepoService repoService) {
        this.repoService = repoService;
    }

    // Connect a GitHub repository
    @PostMapping
    public ResponseEntity<RepoResponse> connect(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody ConnectRepoRequest request
    ) {

        Long userId = getUserId(jwt);

        Repo repo = repoService.connect(
                userId,
                request.fullName()
        );

        return ResponseEntity
                .created(URI.create("/api/repos/" + repo.getId()))
                .body(RepoResponse.from(repo));
    }

    // List all connected repositories of logged-in user
    @GetMapping
    public List<RepoResponse> list(
            @AuthenticationPrincipal Jwt jwt
    ) {

        Long userId = getUserId(jwt);

        return repoService.listConnected(userId)
                .stream()
                .map(RepoResponse::from)
                .toList();
    }

    // Extract authenticated user ID from JWT
    private Long getUserId(Jwt jwt) {

        return Long.valueOf(jwt.getSubject());
    }
}
