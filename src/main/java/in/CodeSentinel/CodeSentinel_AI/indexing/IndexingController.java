
package in.CodeSentinel.CodeSentinel_AI.indexing;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.net.URI;

@RestController
@RequestMapping("/api")
public class IndexingController {

    private final IndexingService indexingService;

    public IndexingController(IndexingService indexingService) {
        this.indexingService = indexingService;
    }

    @PostMapping("/repos/{repoId}/index")
    public ResponseEntity<IndexJobResponse> startIndexing(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable Long repoId
    ) {

        IndexJob job = indexingService.startIndexing(
                Long.valueOf(jwt.getSubject()),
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
