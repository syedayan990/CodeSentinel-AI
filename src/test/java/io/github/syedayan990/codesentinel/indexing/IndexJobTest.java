package io.github.syedayan990.codesentinel.indexing;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pure unit tests for IndexJob state transitions and IndexJobResponse
 * progress calculation. No Spring context, database or Redis.
 */
class IndexJobTest {

    @Test
    void newJobIsQueuedAndNotFinished() {
        IndexJob job = new IndexJob(1L, 7L);

        assertThat(job.getRepoId()).isEqualTo(1L);
        assertThat(job.getUserId()).isEqualTo(7L);
        assertThat(job.getStatus()).isEqualTo(IndexJobStatus.QUEUED);
        assertThat(job.getPhase()).isNull();
        assertThat(job.getProcessedFiles()).isZero();
        assertThat(job.getTotalFiles()).isZero();
        assertThat(job.getStartedAt()).isNull();
        assertThat(job.getFinishedAt()).isNull();
        assertThat(job.isFinished()).isFalse();
    }

    @Test
    void startMovesToRunningFetchingAndKeepsFirstStartedAt() {
        IndexJob job = new IndexJob(1L, 7L);

        job.start();
        Instant firstStart = job.getStartedAt();

        assertThat(job.getStatus()).isEqualTo(IndexJobStatus.RUNNING);
        assertThat(job.getPhase()).isEqualTo(IndexPhase.FETCHING);
        assertThat(firstStart).isNotNull();
        assertThat(job.isFinished()).isFalse();

        // A restart after recovery must not overwrite the original start time.
        job.requeue();
        job.start();
        assertThat(job.getStartedAt()).isSameAs(firstStart);
    }

    @Test
    void planProgressAndPhaseAreRecorded() {
        IndexJob job = new IndexJob(1L, 7L);
        job.start();

        job.setPlan(208, "abc123");
        job.progress(104);
        job.phase(IndexPhase.EMBEDDING);

        assertThat(job.getTotalFiles()).isEqualTo(208);
        assertThat(job.getCommitSha()).isEqualTo("abc123");
        assertThat(job.getProcessedFiles()).isEqualTo(104);
        assertThat(job.getPhase()).isEqualTo(IndexPhase.EMBEDDING);
    }

    @Test
    void doneSetsTerminalStateAndClearsPhase() {
        IndexJob job = new IndexJob(1L, 7L);
        job.start();
        job.phase(IndexPhase.SAVING);

        job.done(1020);

        assertThat(job.getStatus()).isEqualTo(IndexJobStatus.DONE);
        assertThat(job.getPhase()).isNull();
        assertThat(job.getChunksCreated()).isEqualTo(1020);
        assertThat(job.getFinishedAt()).isNotNull();
        assertThat(job.isFinished()).isTrue();
    }

    @Test
    void failSetsTerminalStateAndTruncatesLongMessages() {
        IndexJob job = new IndexJob(1L, 7L);
        job.start();

        job.fail("x".repeat(1500));

        assertThat(job.getStatus()).isEqualTo(IndexJobStatus.FAILED);
        assertThat(job.getErrorMessage()).hasSize(1000);
        assertThat(job.getFinishedAt()).isNotNull();
        assertThat(job.isFinished()).isTrue();
    }

    @Test
    void failAcceptsNullAndShortMessages() {
        IndexJob a = new IndexJob(1L, 7L);
        a.fail(null);
        assertThat(a.getErrorMessage()).isNull();
        assertThat(a.getStatus()).isEqualTo(IndexJobStatus.FAILED);

        IndexJob b = new IndexJob(1L, 7L);
        b.fail("Queue unavailable");
        assertThat(b.getErrorMessage()).isEqualTo("Queue unavailable");
    }

    @Test
    void requeueResetsStatusPhaseAndProgress() {
        IndexJob job = new IndexJob(1L, 7L);
        job.start();
        job.setPlan(10, "sha");
        job.progress(6);
        job.phase(IndexPhase.EMBEDDING);

        job.requeue();

        assertThat(job.getStatus()).isEqualTo(IndexJobStatus.QUEUED);
        assertThat(job.getPhase()).isNull();
        assertThat(job.getProcessedFiles()).isZero();
        assertThat(job.isFinished()).isFalse();
    }

    @Test
    void responseProgressPercentIsZeroWhenNoFilesPlanned() {
        IndexJob job = new IndexJob(1L, 7L);

        IndexJobResponse r = IndexJobResponse.from(job);

        assertThat(r.progressPercent()).isZero();
        assertThat(r.status()).isEqualTo("QUEUED");
        assertThat(r.phase()).isNull();
    }

    @Test
    void responseProgressPercentIsRounded() {
        IndexJob job = new IndexJob(1L, 7L);
        job.start();
        job.setPlan(3, "sha");

        job.progress(1);
        assertThat(IndexJobResponse.from(job).progressPercent()).isEqualTo(33);

        job.progress(2);
        assertThat(IndexJobResponse.from(job).progressPercent()).isEqualTo(67);
    }

    @Test
    void responseReflectsCompletedJob() {
        IndexJob job = new IndexJob(1L, 7L);
        job.start();
        job.setPlan(208, "abc123");
        job.progress(208);
        job.done(1020);

        IndexJobResponse r = IndexJobResponse.from(job);

        assertThat(r.progressPercent()).isEqualTo(100);
        assertThat(r.status()).isEqualTo("DONE");
        assertThat(r.phase()).isNull();
        assertThat(r.processedFiles()).isEqualTo(208);
        assertThat(r.totalFiles()).isEqualTo(208);
        assertThat(r.chunksCreated()).isEqualTo(1020);
        assertThat(r.commitSha()).isEqualTo("abc123");
        assertThat(r.repoId()).isEqualTo(1L);
        assertThat(r.skippedFiles()).isZero();
        assertThat(r.limitReached()).isFalse();
    }

    @Test
    void skippedFilesAreReportedAndSetLimitReached() {
        IndexJob job = new IndexJob(1L, 7L);
        job.setSkippedFiles(42);
        assertThat(job.getSkippedFiles()).isEqualTo(42);
        assertThat(job.isLimitReached()).isTrue();
        IndexJobResponse r = IndexJobResponse.from(job);
        assertThat(r.skippedFiles()).isEqualTo(42);
        assertThat(r.limitReached()).isTrue();

        job.setSkippedFiles(-1);   // a later run under the cap clears it; never negative
        assertThat(job.getSkippedFiles()).isZero();
        assertThat(job.isLimitReached()).isFalse();
    }

    // ---- indexing caps and budget (V12) ----

    @Test
    void theSkippedSampleKeepsAtMostFiftyPathsEachCutToThreeHundredCharacters() {
        IndexJob job = new IndexJob(1L, 7L);
        java.util.List<String> paths = new java.util.ArrayList<>();
        paths.add("x/" + "a".repeat(400) + ".java");
        for (int i = 0; i < 80; i++) {
            paths.add("m/F" + i + ".java");
        }
        job.setSkippedSample(paths);
        assertThat(job.getSkippedSample()).hasSize(IndexJob.MAX_SKIPPED_SAMPLE).startsWith("x/" + "a".repeat(298));
        assertThat(job.getSkippedSample().get(0)).hasSize(300);
        assertThat(job.getSkippedSample().get(1)).isEqualTo("m/F0.java");
        job.setSkippedSample(null);
        assertThat(job.getSkippedSample()).isEmpty();
    }

    @Test
    void theResponseCarriesTheSampleBinaryCountAndEmbeddingReuse() {
        IndexJob job = new IndexJob(1L, 7L);
        job.setSkippedFiles(312);
        job.setSkippedSample(java.util.List.of("a/B.java", "README.md"));
        job.setSkippedBinary(2);
        job.setEmbeddingStats(90, 10, 1234);
        IndexJobResponse r = IndexJobResponse.from(job);
        assertThat(r.skippedFiles()).isEqualTo(312);
        assertThat(r.skippedSample()).containsExactly("a/B.java", "README.md");
        assertThat(r.skippedBinary()).isEqualTo(2);
        assertThat(r.chunksReused()).isEqualTo(90);
        assertThat(r.chunksEmbedded()).isEqualTo(10);
        assertThat(r.embeddingTokens()).isEqualTo(1234);

        job.setEmbeddingStats(-1, -1, -1);
        assertThat(IndexJobResponse.from(job).embeddingTokens()).isZero();
        assertThat(new IndexJob(1L, 7L).getSkippedSample()).isEmpty();
    }
}
