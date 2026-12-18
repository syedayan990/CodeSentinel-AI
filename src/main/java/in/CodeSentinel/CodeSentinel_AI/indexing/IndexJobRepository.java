
package in.CodeSentinel.CodeSentinel_AI.indexing;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface IndexJobRepository extends JpaRepository<IndexJob, Long> {

    List<IndexJob> findAllByStatus(IndexJobStatus status);
}
