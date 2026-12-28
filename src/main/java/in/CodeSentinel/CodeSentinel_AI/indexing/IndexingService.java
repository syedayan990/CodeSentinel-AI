//
//package in.CodeSentinel.CodeSentinel_AI.indexing;
//
//import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
//import in.CodeSentinel.CodeSentinel_AI.repos.Repo;
//import in.CodeSentinel.CodeSentinel_AI.repos.RepoRepository;
//
//import org.slf4j.Logger;
//import org.slf4j.LoggerFactory;
//import org.springframework.dao.DataIntegrityViolationException;
//import org.springframework.http.HttpStatus;
//import org.springframework.stereotype.Service;
//import org.springframework.transaction.annotation.Transactional;
//
//import java.util.Optional;
//
//@Service
//public class IndexingService {
//
//    private static final Logger log =
//            LoggerFactory.getLogger(IndexingService.class);
//
//    private final IndexJobRepository jobRepository;
//    private final RepoRepository repoRepository;
//    private final IndexingQueue queue;
//
//    public IndexingService(
//            IndexJobRepository jobRepository,
//            RepoRepository repoRepository,
//            IndexingQueue queue
//    ) {
//        this.jobRepository = jobRepository;
//        this.repoRepository = repoRepository;
//        this.queue = queue;
//    }
//
//    public IndexJob startIndexing(Long userId, Long repoId) {
//
//        Repo repo = repoRepository.findById(repoId)
//                .filter(r -> r.getUserId().equals(userId))
//                .orElseThrow(() -> new ApiException(
//                        HttpStatus.NOT_FOUND,
//                        "REPO_NOT_FOUND",
//                        "Repository not found."
//                ));
//
//        IndexJob job;
//
//        try {
//            job = jobRepository.saveAndFlush(
//                    new IndexJob(repo.getId(), userId)
//            );
//
//        } catch (DataIntegrityViolationException e) {
//
//            throw new ApiException(
//                    HttpStatus.CONFLICT,
//                    "INDEX_JOB_ALREADY_ACTIVE",
//                    "An indexing job is already queued or running for this repository."
//            );
//        }
//
//        repo.markIndexing();
//        repoRepository.save(repo);
//
//        try {
//            queue.enqueue(job.getId());
//
//        } catch (RuntimeException e) {
//
//            log.error(
//                    "Failed to enqueue index job {}",
//                    job.getId(),
//                    e
//            );
//
//            markFailed(job.getId(), "Queue unavailable");
//
//            throw new ApiException(
//                    HttpStatus.SERVICE_UNAVAILABLE,
//                    "QUEUE_UNAVAILABLE",
//                    "Indexing queue is unavailable. Please try again later."
//            );
//        }
//
//        return job;
//    }
//
//    @Transactional(readOnly = true)
//    public IndexJob getJob(Long userId, Long jobId) {
//
//        return jobRepository.findById(jobId)
//                .filter(j -> j.getUserId().equals(userId))
//                .orElseThrow(() -> new ApiException(
//                        HttpStatus.NOT_FOUND,
//                        "INDEX_JOB_NOT_FOUND",
//                        "Index job not found."
//                ));
//    }
//
//    @Transactional
//    public Optional<IndexJob> markRunning(Long jobId) {
//
//        return jobRepository.findById(jobId)
//                .filter(j -> !j.isFinished())
//                .map(j -> {
//                    j.start();
//                    return j;
//                });
//    }
//
//    @Transactional
//    public void setPlan(Long jobId, int totalFiles, String commitSha) {
//
//        jobRepository.findById(jobId)
//                .ifPresent(j -> j.setPlan(totalFiles, commitSha));
//    }
//
//    @Transactional
//    public void updateProgress(Long jobId, int processedFiles) {
//
//        jobRepository.findById(jobId)
//                .ifPresent(j -> j.progress(processedFiles));
//    }
//
//    @Transactional
//    public void setPhase(Long jobId, IndexPhase phase) {
//
//        jobRepository.findById(jobId)
//                .ifPresent(j -> j.phase(phase));
//    }
//
//    @Transactional
//    public void markDone(
//            Long jobId,
//            int chunksCreated,
//            String commitSha
//    ) {
//
//        jobRepository.findById(jobId).ifPresent(j -> {
//
//            j.done(chunksCreated);
//
//            repoRepository.findById(j.getRepoId())
//                    .ifPresent(r -> r.markReady(commitSha));
//        });
//    }
//
//    @Transactional
//    public void markFailed(Long jobId, String message) {
//
//        jobRepository.findById(jobId).ifPresent(j -> {
//
//            j.fail(message);
//
//            // Explicit save also handles calls from this same service.
//            jobRepository.save(j);
//
//            repoRepository.findById(j.getRepoId()).ifPresent(r -> {
//                r.markFailed();
//                repoRepository.save(r);
//            });
//        });
//    }
//
//    @Transactional
//    public int requeueInterruptedJobs() {
//
//        var running = jobRepository.findAllByStatus(
//                IndexJobStatus.RUNNING
//        );
//
//        running.forEach(IndexJob::requeue);
//
//        return running.size();
//    }
//}

package in.CodeSentinel.CodeSentinel_AI.indexing;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.repos.Repo;
import in.CodeSentinel.CodeSentinel_AI.repos.RepoRepository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Service
public class IndexingService {

    private static final Logger log =
            LoggerFactory.getLogger(IndexingService.class);

    private final IndexJobRepository jobRepository;
    private final RepoRepository repoRepository;
    private final IndexingQueue queue;

    public IndexingService(
            IndexJobRepository jobRepository,
            RepoRepository repoRepository,
            IndexingQueue queue
    ) {
        this.jobRepository = jobRepository;
        this.repoRepository = repoRepository;
        this.queue = queue;
    }

    /**
     * Phase J: the checks that come BEFORE the per-user index rate limit, so a click on a repository that is still
     * indexing is answered 409 without using up the hourly quota: the repository is the user's (404 otherwise) and
     * has no QUEUED or RUNNING job (409 INDEX_JOB_ALREADY_ACTIVE). {@link #startIndexing} still relies on the V3
     * unique index for the race between two requests.
     */
    @Transactional(readOnly = true)
    public void requireStartable(Long userId, Long repoId) {

        repoRepository.findById(repoId)
                .filter(r -> r.getUserId().equals(userId))
                .filter(r -> !r.isDisconnected())          // Phase K: a disconnected repository is not found
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND,
                        "REPO_NOT_FOUND",
                        "Repository not found."
                ));

        if (jobRepository.existsByRepoIdAndStatusIn(repoId,
                List.of(IndexJobStatus.QUEUED, IndexJobStatus.RUNNING))) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "INDEX_JOB_ALREADY_ACTIVE",
                    "An indexing job is already queued or running for this repository."
            );
        }
    }

    public IndexJob startIndexing(Long userId, Long repoId) {

        Repo repo = repoRepository.findById(repoId)
                .filter(r -> r.getUserId().equals(userId))
                .filter(r -> !r.isDisconnected())          // Phase K: a disconnected repository is not found
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND,
                        "REPO_NOT_FOUND",
                        "Repository not found."
                ));

        IndexJob job;

        try {
            job = jobRepository.saveAndFlush(
                    new IndexJob(repo.getId(), userId)
            );

        } catch (DataIntegrityViolationException e) {

            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "INDEX_JOB_ALREADY_ACTIVE",
                    "An indexing job is already queued or running for this repository."
            );
        }

        repo.markIndexing();
        repoRepository.save(repo);

        try {
            queue.enqueue(job.getId());

        } catch (RuntimeException e) {

            log.error(
                    "Failed to enqueue index job {}",
                    job.getId(),
                    e
            );

            markFailed(job.getId(), "Queue unavailable");

            throw new ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "QUEUE_UNAVAILABLE",
                    "Indexing queue is unavailable. Please try again later."
            );
        }

        return job;
    }

    /**
     * Part 11: queues an incremental re-index for a push. Unlike {@link #startIndexing}, the repository stays
     * READY: chat keeps using the current index until the new files replace the old ones in one transaction.
     *
     * @return the queued job, or empty when an index job is already queued or running for this repository
     *         (the caller defers the push; the next job diffs from the indexed commit to the latest head anyway)
     */
    public Optional<IndexJob> startIncremental(Repo repo) {

        IndexJob job;

        try {
            job = jobRepository.saveAndFlush(
                    IndexJob.incremental(repo.getId(), repo.getUserId(), repo.getLastIndexedSha())
            );

        } catch (DataIntegrityViolationException e) {

            // Only the one-active-job-per-repository index means "busy, defer the push".
            // Anything else (e.g. the repository was deleted meanwhile) is a real failure.
            if (isActiveJobConflict(e)) {
                return Optional.empty();
            }

            throw e;
        }

        try {
            queue.enqueue(job.getId());

        } catch (RuntimeException e) {

            log.error("Failed to enqueue incremental index job {}", job.getId(), e);

            markJobFailedKeepRepo(job.getId(), "Queue unavailable");

            throw new ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "QUEUE_UNAVAILABLE",
                    "Indexing queue is unavailable. Please try again later."
            );
        }

        return Optional.of(job);
    }

    /** V3 partial unique index: at most one QUEUED or RUNNING job per repository. */
    static final String ACTIVE_JOB_INDEX = "uq_index_jobs_one_active_per_repo";

    /** True when the violation is the active-job unique index (matched by name, not by SQL state alone). */
    static boolean isActiveJobConflict(Throwable e) {

        for (Throwable t = e; t != null; t = t.getCause()) {

            if (t instanceof org.hibernate.exception.ConstraintViolationException cve
                    && cve.getConstraintName() != null
                    && cve.getConstraintName().toLowerCase(java.util.Locale.ROOT).contains(ACTIVE_JOB_INDEX)) {
                return true;
            }

            if (t.getMessage() != null && t.getMessage().contains(ACTIVE_JOB_INDEX)) {
                return true;
            }
        }

        return false;
    }

    /** Part 11: an incremental job could not use the diff and re-indexes the whole repository instead. */
    @Transactional
    public void switchToFull(Long jobId) {

        jobRepository.findById(jobId).ifPresent(IndexJob::switchToFull);
    }

    @Transactional
    public void setRemovedFiles(Long jobId, int removedFiles) {

        jobRepository.findById(jobId).ifPresent(j -> j.setRemovedFiles(removedFiles));
    }

    /** V11: eligible files skipped by the max-files cap (also sets {@code limit_reached}). */
    @Transactional
    public void setSkippedFiles(Long jobId, int skippedFiles) {

        jobRepository.findById(jobId).ifPresent(j -> j.setSkippedFiles(skippedFiles));
    }

    /** V11 + V12: the skipped count and a bounded sample of the skipped paths (paths only, never contents). */
    @Transactional
    public void setSkippedFiles(Long jobId, int skippedFiles, List<String> sample) {

        jobRepository.findById(jobId).ifPresent(j -> {
            j.setSkippedFiles(skippedFiles);
            j.setSkippedSample(sample);
        });
    }

    /** V12: files skipped because their bytes were binary. */
    @Transactional
    public void setSkippedBinary(Long jobId, int skippedBinary) {

        jobRepository.findById(jobId).ifPresent(j -> j.setSkippedBinary(skippedBinary));
    }

    /** V12: chunks reused, chunks newly embedded and embedding tokens charged by the job. */
    @Transactional
    public void setEmbeddingStats(Long jobId, int reused, int embedded, long tokens) {

        jobRepository.findById(jobId).ifPresent(j -> j.setEmbeddingStats(reused, embedded, tokens));
    }

    /**
     * Phase J: a manual re-index failed, but the repository still has its complete previous index (the caller has
     * checked that). The job keeps the failure reason; the repository goes back to READY at its indexed commit, so
     * it stays usable and the UI can show "Last re-index failed: ...".
     */
    @Transactional
    public void markJobFailedRestoreReady(Long jobId, String message) {

        jobRepository.findById(jobId).ifPresent(j -> {
            j.fail(message);
            jobRepository.save(j);
            repoRepository.findById(j.getRepoId()).ifPresent(r -> {
                if (r.getLastIndexedSha() != null) {
                    r.markReady(r.getLastIndexedSha());
                    repoRepository.save(r);
                }
            });
        });
    }

    /**
     * Part 11: fails only the job. A webhook job started from a READY repository whose previous index is intact,
     * so the repository must not become FAILED (chat would stop working for a transient GitHub error).
     */
    @Transactional
    public void markJobFailedKeepRepo(Long jobId, String message) {

        jobRepository.findById(jobId).ifPresent(j -> {
            j.fail(message);
            jobRepository.save(j);
        });
    }

    @Transactional(readOnly = true)
    public IndexJob getJob(Long userId, Long jobId) {

        return jobRepository.findById(jobId)
                .filter(j -> j.getUserId().equals(userId))
                .orElseThrow(() -> new ApiException(
                        HttpStatus.NOT_FOUND,
                        "INDEX_JOB_NOT_FOUND",
                        "Index job not found."
                ));
    }

    @Transactional
    public Optional<IndexJob> markRunning(Long jobId) {

        return jobRepository.findById(jobId)
                .filter(j -> !j.isFinished())
                .map(j -> {
                    j.start();
                    return j;
                });
    }

    @Transactional
    public void setPlan(Long jobId, int totalFiles, String commitSha) {

        jobRepository.findById(jobId)
                .ifPresent(j -> j.setPlan(totalFiles, commitSha));
    }

    @Transactional
    public void updateProgress(Long jobId, int processedFiles) {

        jobRepository.findById(jobId)
                .ifPresent(j -> j.progress(processedFiles));
    }

    @Transactional
    public void setPhase(Long jobId, IndexPhase phase) {

        jobRepository.findById(jobId)
                .ifPresent(j -> j.phase(phase));
    }

    @Transactional
    public void markDone(
            Long jobId,
            int chunksCreated,
            String commitSha
    ) {

        jobRepository.findById(jobId).ifPresent(j -> {

            j.done(chunksCreated);

            repoRepository.findById(j.getRepoId())
                    .ifPresent(r -> r.markReady(commitSha));
        });
    }

    @Transactional
    public void markFailed(Long jobId, String message) {

        jobRepository.findById(jobId).ifPresent(j -> {

            j.fail(message);

            // Explicit save also handles calls from this same service.
            jobRepository.save(j);

            repoRepository.findById(j.getRepoId()).ifPresent(r -> {
                r.markFailed();
                repoRepository.save(r);
            });
        });
    }

    @Transactional
    public int requeueInterruptedJobs() {

        var running = jobRepository.findAllByStatus(
                IndexJobStatus.RUNNING
        );

        running.forEach(IndexJob::requeue);

        return running.size();
    }

    // P1: Find queued jobs in PostgreSQL for Redis reconciliation.
    @Transactional(readOnly = true)
    public List<Long> findQueuedJobIds() {

        return jobRepository.findAllByStatus(IndexJobStatus.QUEUED)
                .stream()
                .map(IndexJob::getId)
                .sorted()
                .toList();
    }
}