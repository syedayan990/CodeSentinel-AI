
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
        Instant finishedAt,
        /* Part 11: FULL or INCREMENTAL, MANUAL or WEBHOOK, the diff base, and indexed files removed */
        String mode,
        String triggerSource,
        String baseSha,
        int removedFiles,
        /* V11: eligible files not indexed because max-files was reached, and whether that happened */
        int skippedFiles,
        boolean limitReached,
        /* V12 (Phase J): up to 50 skipped paths (no contents), binary files skipped, and embedding reuse / cost */
        java.util.List<String> skippedSample,
        int skippedBinary,
        int chunksReused,
        int chunksEmbedded,
        long embeddingTokens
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
                j.getFinishedAt(),
                j.getMode(),
                j.getTriggerSource(),
                j.getBaseSha(),
                j.getRemovedFiles(),
                j.getSkippedFiles(),
                j.isLimitReached(),
                j.getSkippedSample(),
                j.getSkippedBinary(),
                j.getChunksReused(),
                j.getChunksEmbedded(),
                j.getEmbeddingTokens()
        );
    }
}
