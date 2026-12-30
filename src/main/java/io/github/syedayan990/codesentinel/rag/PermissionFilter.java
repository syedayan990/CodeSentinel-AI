
package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.repos.Repo;
import io.github.syedayan990.codesentinel.repos.RepoRepository;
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
                .filter(r -> !r.isDisconnected())          // A disconnected repository is not found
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
