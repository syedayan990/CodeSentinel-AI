
package in.CodeSentinel.CodeSentinel_AI.repos;

import java.time.Instant;

public record RepoResponse(
        Long id,
        Long githubRepoId,
        String fullName,
        String defaultBranch,
        boolean isPrivate,
        RepoStatus status,
        Instant createdAt
) {

    public static RepoResponse from(Repo repo) {
        return new RepoResponse(
                repo.getId(),
                repo.getGithubRepoId(),
                repo.getFullName(),
                repo.getDefaultBranch(),
                repo.isPrivate(),
                repo.getStatus(),
                repo.getCreatedAt()
        );
    }
}
