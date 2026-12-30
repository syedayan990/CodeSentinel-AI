package io.github.syedayan990.codesentinel.indexing;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.repos.Repo;
import io.github.syedayan990.codesentinel.repos.RepoRepository;
import io.github.syedayan990.codesentinel.repos.RepoStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * IndexingService with mocked JPA repositories and queue. Covers ownership
 * checks, duplicate-active-job protection, queue failure handling and
 * recovery helpers.
 */
@ExtendWith(MockitoExtension.class)
class IndexingServiceTest {

    private static final long OWNER = 7L;
    private static final long OTHER_USER = 99L;

    @Mock
    private IndexJobRepository jobRepository;

    @Mock
    private RepoRepository repoRepository;

    @Mock
    private IndexingQueue queue;

    private IndexingService service;

    @BeforeEach
    void setUp() {
        service = new IndexingService(jobRepository, repoRepository, queue);
    }

    // ---------------------------------------------------------------- helpers

    private static Repo repo(long id, long userId) {
        Repo r = new Repo(userId, 1000L + id, "owner/name", "main", false);
        ReflectionTestUtils.setField(r, "id", id);
        return r;
    }

    private static IndexJob job(long id, long repoId, long userId) {
        IndexJob j = new IndexJob(repoId, userId);
        ReflectionTestUtils.setField(j, "id", id);
        return j;
    }

    private static ApiException apiError(Runnable call) {
        try {
            call.run();
        } catch (ApiException e) {
            return e;
        }
        throw new AssertionError("Expected ApiException");
    }

    // ---------------------------------------------------------- startIndexing

    @Test
    void startIndexingMissingRepoReturns404() {
        when(repoRepository.findById(1L)).thenReturn(Optional.empty());

        ApiException e = apiError(() -> service.startIndexing(OWNER, 1L));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(e.getCode()).isEqualTo("REPO_NOT_FOUND");
        verifyNoInteractions(jobRepository, queue);
    }

    @Test
    void startIndexingOtherUsersRepoReturns404WithoutCreatingJob() {
        Repo foreign = repo(1L, OTHER_USER);
        when(repoRepository.findById(1L)).thenReturn(Optional.of(foreign));

        ApiException e = apiError(() -> service.startIndexing(OWNER, 1L));

        // 404 (not 403) so repository existence is not leaked across users.
        assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(e.getCode()).isEqualTo("REPO_NOT_FOUND");
        assertThat(foreign.getStatus()).isEqualTo(RepoStatus.CONNECTED);
        verifyNoInteractions(jobRepository, queue);
        verify(repoRepository, never()).save(any());
    }

    @Test
    void startIndexingCreatesJobMarksRepoIndexingAndEnqueues() {
        Repo r = repo(1L, OWNER);
        when(repoRepository.findById(1L)).thenReturn(Optional.of(r));
        when(jobRepository.saveAndFlush(any(IndexJob.class)))
                .thenAnswer(inv -> {
                    IndexJob saved = inv.getArgument(0);
                    ReflectionTestUtils.setField(saved, "id", 10L);
                    return saved;
                });

        IndexJob result = service.startIndexing(OWNER, 1L);

        assertThat(result.getId()).isEqualTo(10L);
        assertThat(result.getRepoId()).isEqualTo(1L);
        assertThat(result.getUserId()).isEqualTo(OWNER);
        assertThat(result.getStatus()).isEqualTo(IndexJobStatus.QUEUED);
        assertThat(r.getStatus()).isEqualTo(RepoStatus.INDEXING);
        verify(repoRepository).save(r);
        verify(queue).enqueue(10L);
    }

    @Test
    void startIndexingWhileJobActiveReturns409AndDoesNotEnqueue() {
        Repo r = repo(1L, OWNER);
        r.markReady("oldsha");
        when(repoRepository.findById(1L)).thenReturn(Optional.of(r));
        when(jobRepository.saveAndFlush(any(IndexJob.class)))
                .thenThrow(new DataIntegrityViolationException("uq active job"));

        ApiException e = apiError(() -> service.startIndexing(OWNER, 1L));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(e.getCode()).isEqualTo("INDEX_JOB_ALREADY_ACTIVE");
        // Repo state must be untouched by a rejected duplicate request.
        assertThat(r.getStatus()).isEqualTo(RepoStatus.READY);
        assertThat(r.getLastIndexedSha()).isEqualTo("oldsha");
        verify(repoRepository, never()).save(any());
        verifyNoInteractions(queue);
    }

    @Test
    void startIndexingQueueFailureMarksJobAndRepoFailedAndReturns503() {
        Repo r = repo(1L, OWNER);
        IndexJob saved = job(10L, 1L, OWNER);
        when(repoRepository.findById(1L)).thenReturn(Optional.of(r));
        when(jobRepository.saveAndFlush(any(IndexJob.class))).thenReturn(saved);
        when(jobRepository.findById(10L)).thenReturn(Optional.of(saved));
        doThrow(new RedisConnectionFailureException("down"))
                .when(queue).enqueue(10L);

        ApiException e = apiError(() -> service.startIndexing(OWNER, 1L));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(e.getCode()).isEqualTo("QUEUE_UNAVAILABLE");
        assertThat(saved.getStatus()).isEqualTo(IndexJobStatus.FAILED);
        assertThat(saved.getErrorMessage()).isEqualTo("Queue unavailable");
        assertThat(r.getStatus()).isEqualTo(RepoStatus.FAILED);
        verify(jobRepository).save(saved);
    }

    // ----------------------------------------------------------------- getJob

    @Test
    void getJobMissingReturns404() {
        when(jobRepository.findById(5L)).thenReturn(Optional.empty());

        ApiException e = apiError(() -> service.getJob(OWNER, 5L));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(e.getCode()).isEqualTo("INDEX_JOB_NOT_FOUND");
    }

    @Test
    void getJobOwnedByOtherUserReturns404() {
        when(jobRepository.findById(5L))
                .thenReturn(Optional.of(job(5L, 1L, OTHER_USER)));

        ApiException e = apiError(() -> service.getJob(OWNER, 5L));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(e.getCode()).isEqualTo("INDEX_JOB_NOT_FOUND");
    }

    @Test
    void getJobReturnsOwnJob() {
        IndexJob j = job(5L, 1L, OWNER);
        when(jobRepository.findById(5L)).thenReturn(Optional.of(j));

        assertThat(service.getJob(OWNER, 5L)).isSameAs(j);
    }

    // ------------------------------------------------------- worker callbacks

    @Test
    void markRunningStartsQueuedJob() {
        IndexJob j = job(5L, 1L, OWNER);
        when(jobRepository.findById(5L)).thenReturn(Optional.of(j));

        assertThat(service.markRunning(5L)).containsSame(j);
        assertThat(j.getStatus()).isEqualTo(IndexJobStatus.RUNNING);
    }

    @Test
    void markRunningSkipsFinishedAndMissingJobs() {
        IndexJob done = job(5L, 1L, OWNER);
        done.done(3);
        IndexJob failed = job(6L, 1L, OWNER);
        failed.fail("boom");
        when(jobRepository.findById(5L)).thenReturn(Optional.of(done));
        when(jobRepository.findById(6L)).thenReturn(Optional.of(failed));
        when(jobRepository.findById(7L)).thenReturn(Optional.empty());

        assertThat(service.markRunning(5L)).isEmpty();
        assertThat(service.markRunning(6L)).isEmpty();
        assertThat(service.markRunning(7L)).isEmpty();
        assertThat(done.getStatus()).isEqualTo(IndexJobStatus.DONE);
        assertThat(failed.getStatus()).isEqualTo(IndexJobStatus.FAILED);
    }

    @Test
    void setPlanProgressAndPhaseUpdateJob() {
        IndexJob j = job(5L, 1L, OWNER);
        when(jobRepository.findById(5L)).thenReturn(Optional.of(j));

        service.setPlan(5L, 208, "abc");
        service.updateProgress(5L, 100);
        service.setPhase(5L, IndexPhase.SAVING);

        assertThat(j.getTotalFiles()).isEqualTo(208);
        assertThat(j.getCommitSha()).isEqualTo("abc");
        assertThat(j.getProcessedFiles()).isEqualTo(100);
        assertThat(j.getPhase()).isEqualTo(IndexPhase.SAVING);
    }

    @Test
    void markDoneCompletesJobAndMarksRepoReady() {
        IndexJob j = job(5L, 1L, OWNER);
        j.start();
        Repo r = repo(1L, OWNER);
        r.markIndexing();
        when(jobRepository.findById(5L)).thenReturn(Optional.of(j));
        when(repoRepository.findById(1L)).thenReturn(Optional.of(r));

        service.markDone(5L, 1020, "abc123");

        assertThat(j.getStatus()).isEqualTo(IndexJobStatus.DONE);
        assertThat(j.getChunksCreated()).isEqualTo(1020);
        assertThat(r.getStatus()).isEqualTo(RepoStatus.READY);
        assertThat(r.getLastIndexedSha()).isEqualTo("abc123");
    }

    @Test
    void markFailedFailsJobAndRepoAndSavesBoth() {
        IndexJob j = job(5L, 1L, OWNER);
        Repo r = repo(1L, OWNER);
        when(jobRepository.findById(5L)).thenReturn(Optional.of(j));
        when(repoRepository.findById(1L)).thenReturn(Optional.of(r));

        service.markFailed(5L, "boom");

        assertThat(j.getStatus()).isEqualTo(IndexJobStatus.FAILED);
        assertThat(j.getErrorMessage()).isEqualTo("boom");
        assertThat(r.getStatus()).isEqualTo(RepoStatus.FAILED);
        verify(jobRepository).save(j);
        verify(repoRepository).save(r);
    }

    @Test
    void markFailedForMissingJobIsNoOp() {
        when(jobRepository.findById(5L)).thenReturn(Optional.empty());

        service.markFailed(5L, "boom");

        verify(jobRepository, never()).save(any());
        verify(repoRepository, never()).findById(anyLong());
    }

    // --------------------------------------------------------------- recovery

    @Test
    void requeueInterruptedJobsRequeuesAllRunningJobs() {
        IndexJob a = job(1L, 1L, OWNER);
        a.start();
        a.progress(50);
        IndexJob b = job(2L, 2L, OWNER);
        b.start();
        when(jobRepository.findAllByStatus(IndexJobStatus.RUNNING))
                .thenReturn(List.of(a, b));

        assertThat(service.requeueInterruptedJobs()).isEqualTo(2);
        assertThat(a.getStatus()).isEqualTo(IndexJobStatus.QUEUED);
        assertThat(a.getProcessedFiles()).isZero();
        assertThat(b.getStatus()).isEqualTo(IndexJobStatus.QUEUED);
    }

    @Test
    void requeueInterruptedJobsWithNothingRunningReturnsZero() {
        when(jobRepository.findAllByStatus(IndexJobStatus.RUNNING))
                .thenReturn(List.of());

        assertThat(service.requeueInterruptedJobs()).isZero();
    }

    @Test
    void findQueuedJobIdsReturnsSortedIds() {
        when(jobRepository.findAllByStatus(IndexJobStatus.QUEUED))
                .thenReturn(List.of(job(9L, 1L, OWNER), job(2L, 2L, OWNER), job(5L, 3L, OWNER)));

        assertThat(service.findQueuedJobIds()).containsExactly(2L, 5L, 9L);
    }

    @Test
    void apiErrorHelperFailsWhenNoExceptionThrown() {
        // Guard: make sure the helper above can't silently pass.
        assertThatThrownBy(() -> apiError(() -> { }))
                .isInstanceOf(AssertionError.class);
    }

    // ------------------------------------------------- startIncremental

    private static final String INDEXED = "a".repeat(40);

    private static Repo readyRepo() {
        Repo r = repo(1L, OWNER);
        r.markReady(INDEXED);
        return r;
    }

    /** The PostgreSQL error as Spring reports it for the V3 one-active-job index. */
    private static DataIntegrityViolationException activeJobViolation() {
        java.sql.SQLException sql = new java.sql.SQLException(
                "ERROR: duplicate key value violates unique constraint", "23505");
        return new DataIntegrityViolationException("could not execute statement",
                new org.hibernate.exception.ConstraintViolationException(
                        "could not execute statement", sql, IndexingService.ACTIVE_JOB_INDEX));
    }

    @Test
    void startIncrementalQueuesAWebhookJobFromTheIndexedCommitAndLeavesTheRepoReady() {
        Repo r = readyRepo();
        when(jobRepository.saveAndFlush(any(IndexJob.class))).thenAnswer(inv -> {
            IndexJob j = inv.getArgument(0);
            ReflectionTestUtils.setField(j, "id", 10L);
            return j;
        });

        Optional<IndexJob> started = service.startIncremental(r);

        assertThat(started).isPresent();
        IndexJob j = started.get();
        assertThat(j.isIncremental()).isTrue();
        assertThat(j.isWebhookTriggered()).isTrue();
        assertThat(j.getBaseSha()).isEqualTo(INDEXED);
        assertThat(j.getRepoId()).isEqualTo(1L);
        assertThat(j.getUserId()).isEqualTo(OWNER);
        verify(queue).enqueue(10L);
        // Chat keeps using the current index: the repository is not switched to INDEXING.
        assertThat(r.getStatus()).isEqualTo(RepoStatus.READY);
        verifyNoInteractions(repoRepository);
    }

    @Test
    void startIncrementalWhileAJobIsActiveReturnsEmptyAndQueuesNothing() {
        when(jobRepository.saveAndFlush(any(IndexJob.class))).thenThrow(activeJobViolation());

        assertThat(service.startIncremental(readyRepo())).isEmpty();

        verifyNoInteractions(queue, repoRepository);
    }

    @Test
    void theActiveJobIndexIsAlsoRecognisedFromTheDriverMessage() {
        when(jobRepository.saveAndFlush(any(IndexJob.class))).thenThrow(new DataIntegrityViolationException(
                "duplicate key value violates unique constraint \"uq_index_jobs_one_active_per_repo\""));

        assertThat(service.startIncremental(readyRepo())).isEmpty();

        verifyNoInteractions(queue);
    }

    @Test
    void anyOtherIntegrityViolationIsAFailureNotABusyRepository() {
        // e.g. the repository was deleted between the lookup and the insert.
        DataIntegrityViolationException fk = new DataIntegrityViolationException("fk",
                new org.hibernate.exception.ConstraintViolationException("fk",
                        new java.sql.SQLException("violates foreign key constraint", "23503"),
                        "index_jobs_repo_id_fkey"));
        when(jobRepository.saveAndFlush(any(IndexJob.class))).thenThrow(fk);

        assertThatThrownBy(() -> service.startIncremental(readyRepo())).isSameAs(fk);

        verifyNoInteractions(queue);
    }

    @Test
    void theActiveJobCheckMatchesOnlyTheNamedIndex() {
        assertThat(IndexingService.isActiveJobConflict(activeJobViolation())).isTrue();
        assertThat(IndexingService.isActiveJobConflict(new DataIntegrityViolationException("uq active job"))).isFalse();
        assertThat(IndexingService.isActiveJobConflict(new DataIntegrityViolationException("x",
                new org.hibernate.exception.ConstraintViolationException("x", null, "chk_index_jobs_mode")))).isFalse();
        assertThat(IndexingService.isActiveJobConflict(new RuntimeException((String) null))).isFalse();
    }

    @Test
    void startIncrementalQueueFailureFailsOnlyTheJobAndReturns503() {
        Repo r = readyRepo();
        IndexJob saved = IndexJob.incremental(1L, OWNER, INDEXED);
        ReflectionTestUtils.setField(saved, "id", 10L);
        when(jobRepository.saveAndFlush(any(IndexJob.class))).thenReturn(saved);
        when(jobRepository.findById(10L)).thenReturn(Optional.of(saved));
        doThrow(new RedisConnectionFailureException("down")).when(queue).enqueue(10L);

        ApiException e = apiError(() -> service.startIncremental(r));

        assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(e.getCode()).isEqualTo("QUEUE_UNAVAILABLE");
        assertThat(saved.getStatus()).isEqualTo(IndexJobStatus.FAILED);
        assertThat(saved.getErrorMessage()).isEqualTo("Queue unavailable");
        assertThat(r.getStatus()).isEqualTo(RepoStatus.READY);
        assertThat(r.getLastIndexedSha()).isEqualTo(INDEXED);
        verify(jobRepository).save(saved);
        verifyNoInteractions(repoRepository);
    }

    @Test
    void switchToFullKeepsTheBaseAndTheWebhookOrigin() {
        IndexJob j = IndexJob.incremental(1L, OWNER, INDEXED);
        when(jobRepository.findById(10L)).thenReturn(Optional.of(j));

        service.switchToFull(10L);

        assertThat(j.isIncremental()).isFalse();
        assertThat(j.isWebhookTriggered()).isTrue();
        assertThat(j.getBaseSha()).isEqualTo(INDEXED);
    }

    @Test
    void setRemovedFilesIsStoredAndNeverNegative() {
        IndexJob j = IndexJob.incremental(1L, OWNER, INDEXED);
        when(jobRepository.findById(10L)).thenReturn(Optional.of(j));

        service.setRemovedFiles(10L, 3);
        assertThat(j.getRemovedFiles()).isEqualTo(3);
        service.setRemovedFiles(10L, -1);
        assertThat(j.getRemovedFiles()).isZero();
    }

    @Test
    void markJobFailedKeepRepoNeverTouchesTheRepository() {
        IndexJob j = IndexJob.incremental(1L, OWNER, INDEXED);
        when(jobRepository.findById(10L)).thenReturn(Optional.of(j));

        service.markJobFailedKeepRepo(10L, "GITHUB_RATE_LIMITED: slow down");

        assertThat(j.getStatus()).isEqualTo(IndexJobStatus.FAILED);
        assertThat(j.getErrorMessage()).isEqualTo("GITHUB_RATE_LIMITED: slow down");
        verify(jobRepository).save(j);
        verifyNoInteractions(repoRepository);
    }

    @Test
    void aFailedReIndexKeepsTheReasonAndPutsTheRepositoryBackToReadyAtItsIndexedCommit() {
        IndexJob j = new IndexJob(1L, OWNER);
        Repo r = readyRepo();
        r.markIndexing();
        when(jobRepository.findById(10L)).thenReturn(Optional.of(j));
        when(repoRepository.findById(1L)).thenReturn(Optional.of(r));

        service.markJobFailedRestoreReady(10L, "INDEX_BUDGET_EXCEEDED: over budget");

        assertThat(j.getStatus()).isEqualTo(IndexJobStatus.FAILED);
        assertThat(j.getErrorMessage()).isEqualTo("INDEX_BUDGET_EXCEEDED: over budget");
        assertThat(r.getStatus()).isEqualTo(RepoStatus.READY);
        assertThat(r.getLastIndexedSha()).isEqualTo(INDEXED);
    }

    @Test
    void phaseJCountersAreStoredOnTheJob() {
        IndexJob j = new IndexJob(1L, OWNER);
        when(jobRepository.findById(10L)).thenReturn(Optional.of(j));

        service.setSkippedFiles(10L, 3, List.of("a/B.java"));
        service.setSkippedBinary(10L, 2);
        service.setEmbeddingStats(10L, 5, 1, 40);

        assertThat(j.getSkippedFiles()).isEqualTo(3);
        assertThat(j.getSkippedSample()).containsExactly("a/B.java");
        assertThat(j.getSkippedBinary()).isEqualTo(2);
        assertThat(j.getChunksReused()).isEqualTo(5);
        assertThat(j.getChunksEmbedded()).isEqualTo(1);
        assertThat(j.getEmbeddingTokens()).isEqualTo(40);
    }

    @Test
    void incrementalJobHelpersIgnoreAMissingJob() {
        when(jobRepository.findById(anyLong())).thenReturn(Optional.empty());

        service.switchToFull(1L);
        service.setRemovedFiles(1L, 2);
        service.markJobFailedKeepRepo(1L, "x");

        verify(jobRepository, never()).save(any());
        verifyNoInteractions(repoRepository);
    }
}
