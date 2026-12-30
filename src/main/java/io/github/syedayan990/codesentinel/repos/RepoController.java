
package io.github.syedayan990.codesentinel.repos;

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
    /** Soft disconnect, latest job in the list, job history. */
    private final RepoDisconnectService disconnects;
    private final io.github.syedayan990.codesentinel.indexing.IndexJobRepository jobs;

    /** Largest page of GET /api/repos/{id}/index-jobs. */
    static final int MAX_PAGE_SIZE = 50;

    public RepoController(RepoService repoService, RepoDisconnectService disconnects,
                          io.github.syedayan990.codesentinel.indexing.IndexJobRepository jobs) {
        this.repoService = repoService;
        this.disconnects = disconnects;
        this.jobs = jobs;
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

        List<Repo> repos = repoService.listConnected(userId);
        // The newest index job of each repository (one query), so the row details survive a reload
        java.util.Map<Long, io.github.syedayan990.codesentinel.indexing.IndexJob> latest = repos.isEmpty()
                ? java.util.Map.of()
                : jobs.findLatestForRepos(repos.stream().map(Repo::getId).toList()).stream()
                        .collect(java.util.stream.Collectors.toMap(
                                io.github.syedayan990.codesentinel.indexing.IndexJob::getRepoId, j -> j, (a, b) -> a));

        return repos.stream()
                .map(r -> RepoResponse.from(r, latest.get(r.getId())))
                .toList();
    }

    /** Soft disconnect. 204; 404 unknown / foreign / disconnected; 409 REPO_BUSY while indexing or reviewing. */
    @DeleteMapping("/{repoId}")
    public ResponseEntity<Void> disconnect(@AuthenticationPrincipal Jwt jwt, @PathVariable Long repoId) {
        disconnects.disconnect(getUserId(jwt), repoId);
        return ResponseEntity.noContent().build();
    }

    /** The repository's index jobs, newest first (page from 0, size 1..50, default 20). */
    @GetMapping("/{repoId}/index-jobs")
    public PageResponse<io.github.syedayan990.codesentinel.indexing.IndexJobResponse> indexJobs(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long repoId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        Repo repo = repoService.requireOwned(getUserId(jwt), repoId);
        PageResponse.check(page, size, MAX_PAGE_SIZE);
        var result = jobs.findByRepoIdOrderByCreatedAtDescIdDesc(repo.getId(),
                org.springframework.data.domain.PageRequest.of(page, size));
        return new PageResponse<>(result.getContent().stream()
                .map(io.github.syedayan990.codesentinel.indexing.IndexJobResponse::from).toList(),
                page, size, result.getTotalElements());
    }

    // Extract authenticated user ID from JWT
    private Long getUserId(Jwt jwt) {

        return Long.valueOf(jwt.getSubject());
    }
}
