
package io.github.syedayan990.codesentinel.repos;

import java.time.Instant;

public record RepoResponse(
        Long id,
        Long githubRepoId,
        String fullName,
        String defaultBranch,
        boolean isPrivate,
        RepoStatus status,
        Instant createdAt,
        /* The newest index job (null when none), so the job details survive a reload */
        io.github.syedayan990.codesentinel.indexing.IndexJobResponse latestJob
) {

    public static RepoResponse from(Repo repo) {
        return from(repo, null);
    }

    public static RepoResponse from(Repo repo, io.github.syedayan990.codesentinel.indexing.IndexJob latestJob) {
        return new RepoResponse(
                repo.getId(),
                repo.getGithubRepoId(),
                repo.getFullName(),
                repo.getDefaultBranch(),
                repo.isPrivate(),
                repo.getStatus(),
                repo.getCreatedAt(),
                latestJob == null ? null : io.github.syedayan990.codesentinel.indexing.IndexJobResponse.from(latestJob)
        );
    }
}
