
package in.CodeSentinel.CodeSentinel_AI.repos;

import java.time.Instant;

public record RepoResponse(
        Long id,
        Long githubRepoId,
        String fullName,
        String defaultBranch,
        boolean isPrivate,
        RepoStatus status,
        Instant createdAt,
        /* Phase K: the newest index job (null when none), so the job details survive a reload */
        in.CodeSentinel.CodeSentinel_AI.indexing.IndexJobResponse latestJob
) {

    public static RepoResponse from(Repo repo) {
        return from(repo, null);
    }

    public static RepoResponse from(Repo repo, in.CodeSentinel.CodeSentinel_AI.indexing.IndexJob latestJob) {
        return new RepoResponse(
                repo.getId(),
                repo.getGithubRepoId(),
                repo.getFullName(),
                repo.getDefaultBranch(),
                repo.isPrivate(),
                repo.getStatus(),
                repo.getCreatedAt(),
                latestJob == null ? null : in.CodeSentinel.CodeSentinel_AI.indexing.IndexJobResponse.from(latestJob)
        );
    }
}
