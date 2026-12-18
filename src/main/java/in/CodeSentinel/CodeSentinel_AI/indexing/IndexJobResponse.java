
package in.CodeSentinel.CodeSentinel_AI.indexing;

import java.time.Instant;

public record IndexJobResponse(
        Long id,
        Long repoId,
        String status,
        String phase,
        int processedFiles,
        int totalFiles,
        int progressPercent,
        int chunksCreated,
        String commitSha,
        String errorMessage,
        Instant startedAt,
        Instant finishedAt
) {

    public static IndexJobResponse from(IndexJob j) {

        int percent = j.getTotalFiles() == 0 ? 0
                : (int) Math.round(
                100.0 * j.getProcessedFiles() / j.getTotalFiles()
        );

        return new IndexJobResponse(
                j.getId(),
                j.getRepoId(),
                j.getStatus().name(),
                j.getPhase() == null ? null : j.getPhase().name(),
                j.getProcessedFiles(),
                j.getTotalFiles(),
                percent,
                j.getChunksCreated(),
                j.getCommitSha(),
                j.getErrorMessage(),
                j.getStartedAt(),
                j.getFinishedAt()
        );
    }
}
