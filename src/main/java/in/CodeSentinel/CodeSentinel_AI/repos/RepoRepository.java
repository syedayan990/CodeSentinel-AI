
package in.CodeSentinel.CodeSentinel_AI.repos;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface RepoRepository extends JpaRepository<Repo, Long> {

    boolean existsByUserIdAndGithubRepoId(
            Long userId,
            Long githubRepoId
    );

    Optional<Repo> findByUserIdAndGithubRepoId(
            Long userId,
            Long githubRepoId
    );

    List<Repo> findAllByUserIdOrderByCreatedAtDesc(
            Long userId
    );

    /** Part 11: every user's row for one GitHub repository (a push names the GitHub repository id). */
    List<Repo> findAllByGithubRepoId(
            Long githubRepoId
    );
}
