
package in.CodeSentinel.CodeSentinel_AI.indexing;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface IndexJobRepository extends JpaRepository<IndexJob, Long> {

    List<IndexJob> findAllByStatus(IndexJobStatus status);

    /** Phase J: a QUEUED or RUNNING job exists for the repository (checked before the index rate limit). */
    boolean existsByRepoIdAndStatusIn(Long repoId, java.util.Collection<IndexJobStatus> statuses);

    /** Phase K: the newest job of each repository (for the repository list). */
    @org.springframework.data.jpa.repository.Query(value = """
            SELECT DISTINCT ON (repo_id) * FROM index_jobs
            WHERE repo_id IN (:ids)
            ORDER BY repo_id, created_at DESC, id DESC""", nativeQuery = true)
    List<IndexJob> findLatestForRepos(@org.springframework.data.repository.query.Param("ids") java.util.Collection<Long> ids);

    /** Phase K: one repository's jobs, newest first. */
    org.springframework.data.domain.Page<IndexJob> findByRepoIdOrderByCreatedAtDescIdDesc(
            Long repoId, org.springframework.data.domain.Pageable pageable);
}
