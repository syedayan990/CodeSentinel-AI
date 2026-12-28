
package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.repos.Repo;
import in.CodeSentinel.CodeSentinel_AI.repos.RepoRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Objects;

@Component
public class PermissionFilter {

    private final RepoRepository repoRepository;

    public PermissionFilter(RepoRepository repoRepository) {
        this.repoRepository = repoRepository;
    }

    public Repo requireIndexedRepo(Long userId, Long repoId) {
        Repo repo = repoRepository.findById(repoId)
                .filter(r -> Objects.equals(r.getUserId(), userId))
                .filter(r -> !r.isDisconnected())          // Phase K: a disconnected repository is not found
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND,
                        "REPO_NOT_FOUND",
                        "Repository not found."
                ));

        if (repo.getLastIndexedSha() == null) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "REPO_NOT_INDEXED",
                    "This repository has not been indexed yet. Start indexing first."
            );
        }

        return repo;
    }
}
