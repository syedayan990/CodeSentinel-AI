
package in.CodeSentinel.CodeSentinel_AI.indexing;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface IndexJobRepository extends JpaRepository<IndexJob, Long> {

    List<IndexJob> findAllByStatus(IndexJobStatus status);

    /** Phase J: a QUEUED or RUNNING job exists for the repository (checked before the index rate limit). */
    boolean existsByRepoIdAndStatusIn(Long repoId, java.util.Collection<IndexJobStatus> statuses);
}
