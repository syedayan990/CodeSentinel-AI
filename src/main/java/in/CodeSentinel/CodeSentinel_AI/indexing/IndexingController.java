
package in.CodeSentinel.CodeSentinel_AI.indexing;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.net.URI;

@RestController
@RequestMapping("/api")
public class IndexingController {

    private final IndexingService indexingService;
    /** Phase J4: per-user limit of POST /repos/{id}/index (null: none, unit tests of the plain flow). */
    private final IndexRateLimiter rateLimiter;
    /** Phase J4: refuse early when today's indexing budget is used up (null: none). */
    private final IndexingBudget budget;

    public IndexingController(IndexingService indexingService) {
        this(indexingService, null, null);
    }

    @Autowired
    public IndexingController(IndexingService indexingService, IndexRateLimiter rateLimiter, IndexingBudget budget) {
        this.indexingService = indexingService;
        this.rateLimiter = rateLimiter;
        this.budget = budget;
    }

    /**
     * Phase J4 order: the repository is the user's and has no active job (404 / 409, the quota is not used), then
     * the hourly limit (429 RATE_LIMITED + Retry-After), then the daily indexing budget (429 INDEX_BUDGET_EXCEEDED +
     * Retry-After; 503 when it cannot be checked), then the job is queued.
     */
    @PostMapping("/repos/{repoId}/index")
    public ResponseEntity<IndexJobResponse> startIndexing(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long repoId
    ) {

        Long userId = Long.valueOf(jwt.getSubject());

        if (rateLimiter != null || budget != null) {
            indexingService.requireStartable(userId, repoId);
        }
        if (rateLimiter != null) {
            rateLimiter.acquire(userId);
        }
        if (budget != null) {
            budget.requireAvailable(userId);
        }

        IndexJob job = indexingService.startIndexing(
                userId,
                repoId
        );

        return ResponseEntity.accepted()
                .location(URI.create("/api/index-jobs/" + job.getId()))
                .body(IndexJobResponse.from(job));
    }

    @GetMapping("/index-jobs/{jobId}")
    public IndexJobResponse getJob(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long jobId
    ) {

        return IndexJobResponse.from(
                indexingService.getJob(
                        Long.valueOf(jwt.getSubject()),
                        jobId
                )
        );
    }
}
