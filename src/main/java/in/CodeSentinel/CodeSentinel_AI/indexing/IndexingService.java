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

    public IndexJob startIndexing(Long userId, Long repoId) {

        Repo repo = repoRepository.findById(repoId)
                .filter(r -> r.getUserId().equals(userId))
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