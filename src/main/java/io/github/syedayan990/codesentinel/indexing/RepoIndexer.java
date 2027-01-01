
package io.github.syedayan990.codesentinel.indexing;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.github.GitHubClient;
import io.github.syedayan990.codesentinel.github.GitHubRetrier;
import io.github.syedayan990.codesentinel.github.GitHubTree;
import io.github.syedayan990.codesentinel.github.GitHubTreeEntry;
import io.github.syedayan990.codesentinel.indexing.chunking.*;
import io.github.syedayan990.codesentinel.repos.Repo;
import io.github.syedayan990.codesentinel.repos.RepoRepository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

@Component
public class RepoIndexer {

    private static final Logger log =
            LoggerFactory.getLogger(RepoIndexer.class);

    private final IndexingService indexingService;
    private final RepoRepository repoRepository;
    private final GitHubClient gitHub;
    private final JavaAstChunker chunker;
    private final ChunkEmbedder embedder;
    private final ChunkStore chunkStore;
    private final IndexingProperties props;
    private final String embeddingModelName;
    /** Webhook jobs re-index only changed files (null = always full). */
    private final IncrementalIndexer incremental;
    /** Which files are indexed and in which order (shared with {@link IncrementalIndexer}). */
    private final IndexableFiles policy;
    /** Java AST, Markdown sections or line windows, by {@link #policy}. */
    private final FileChunker fileChunker;
    /** Retries rate-limited / transient GitHub responses (one session per job). */
    private final GitHubRetrier retrier;

    /** The retrier configured by {@code app.indexing.github-retry.*}. */
    static GitHubRetrier retrierFor(IndexingProperties props) {
        IndexingProperties.GitHubRetry r = props.githubRetry();
        return new GitHubRetrier(r.maxWait(), r.maxTotal(), r.maxAttempts());
    }

    public RepoIndexer(
            IndexingService indexingService,
            RepoRepository repoRepository,
            GitHubClient gitHub,
            JavaAstChunker chunker,
            ChunkEmbedder embedder,
            ChunkStore chunkStore,
            IndexingProperties props,
            @Value("${spring.ai.openai.embedding.model}") String embeddingModelName
    ) {
        this(indexingService, repoRepository, gitHub, chunker, embedder, chunkStore, props, embeddingModelName, null);
    }

    @Autowired
    public RepoIndexer(
            IndexingService indexingService,
            RepoRepository repoRepository,
            GitHubClient gitHub,
            JavaAstChunker chunker,
            ChunkEmbedder embedder,
            ChunkStore chunkStore,
            IndexingProperties props,
            @Value("${spring.ai.openai.embedding.model}") String embeddingModelName,
            IncrementalIndexer incremental
    ) {
        this(indexingService, repoRepository, gitHub, chunker, embedder, chunkStore, props, embeddingModelName,
                incremental, retrierFor(props));
    }

    /** With an explicit retrier (tests pass one with a fake clock and sleeper). */
    public RepoIndexer(
            IndexingService indexingService,
            RepoRepository repoRepository,
            GitHubClient gitHub,
            JavaAstChunker chunker,
            ChunkEmbedder embedder,
            ChunkStore chunkStore,
            IndexingProperties props,
            String embeddingModelName,
            IncrementalIndexer incremental,
            GitHubRetrier retrier
    ) {
        this.retrier = retrier;
        this.incremental = incremental;
        this.indexingService = indexingService;
        this.repoRepository = repoRepository;
        this.gitHub = gitHub;
        this.chunker = chunker;
        this.embedder = embedder;
        this.chunkStore = chunkStore;
        this.props = props;
        this.embeddingModelName = embeddingModelName;
        this.policy = IndexableFiles.of(props);
        this.fileChunker = new FileChunker(policy, chunker);
    }

    public void index(Long jobId) {

        var maybeJob = indexingService.markRunning(jobId);

        if (maybeJob.isEmpty()) {
            log.info(
                    "Skipping job {}: not found or already finished",
                    jobId
            );
            return;
        }

        IndexJob job = maybeJob.get();
        long started = System.currentTimeMillis();

        try {

            Repo repo = repoRepository.findById(job.getRepoId())
                    .orElseThrow(() ->
                            new IllegalStateException(
                                    "Repo not found for job " + jobId
                            )
                    );

            // A webhook job first tries to re-index only the changed files.
            if (job.isIncremental() && incremental != null) {
                if (incremental.run(job, repo)) {
                    return;
                }
                indexingService.switchToFull(jobId);
                log.info("Job {}: diff not usable; re-indexing all files", jobId);
            }

            Long userId = job.getUserId();
            String fullName = repo.getFullName();
            // One retry session (shared rate-limit gate + wait budget) for all GitHub calls of this job
            GitHubRetrier.Session github = retrier.session();

            // Fetch latest commit from GitHub.
            String commitSha = github.call(() -> gitHub.getBranchHeadSha(
                    userId,
                    fullName,
                    repo.getDefaultBranch()
            ));

            // Fetch repository file tree.
            GitHubTree tree = github.call(() -> gitHub.getTree(
                    userId,
                    fullName,
                    commitSha
            ));

            // Never replace a complete index with a partial tree.
            if (tree.truncated()) {
                throw new IllegalStateException(
                        "GitHub tree was truncated. Refusing to save a partial repository index."
                );
            }

            // Select indexable files (shared IndexableFiles policy) within the size limit in tier order (source code,
            // build/config, README/docs, then SQL and the rest), spread round-robin across modules and packages; then
            // apply the max-files cap and record what it skipped (count + a bounded sample of paths).
            List<GitHubTreeEntry> eligible = policy.ordered(tree.tree().stream()
                    .filter(e -> "blob".equals(e.type()))
                    .filter(e -> policy.isIndexable(e.path()))
                    .filter(e -> policy.withinSize(e.path(), e.size()))
                    .toList(), GitHubTreeEntry::path);

            List<GitHubTreeEntry> files = eligible.stream()
                    .limit(props.maxFiles())
                    .toList();
            int skipped = eligible.size() - files.size();

            indexingService.setPlan(
                    jobId,
                    files.size(),
                    commitSha
            );
            indexingService.setSkippedFiles(jobId, skipped, eligible.subList(files.size(), eligible.size()).stream()
                    .limit(IndexJob.MAX_SKIPPED_SAMPLE)
                    .map(GitHubTreeEntry::path)
                    .toList());

            if (skipped > 0) {
                log.warn(
                        "Job {}: max-files {} reached; {} eligible file(s) not indexed",
                        jobId,
                        props.maxFiles(),
                        skipped
                );
            }

            log.info(
                    "Job {}: indexing {} files from {}@{}",
                    jobId,
                    files.size(),
                    fullName,
                    commitSha
            );

            // Parse files and create code chunks and symbols.
            List<CodeChunk> allChunks = new ArrayList<>();
            List<SymbolEntry> allSymbols = new ArrayList<>();

            int[] processed = {0};
            int[] binary = {0};
            int[] contentSkipped = {0};

            // Up to fetch-concurrency blob requests in flight, retried as GitHubRetrier allows; results are
            // processed here in the capped order. A binary file is skipped and counted.
            BlobFetcher.fetchInOrder(files, props.fetchConcurrency(),
                    file -> github.call(() -> gitHub.getBlobText(userId, fullName, file.sha())),
                    (file, fetched) -> {

                        String source = fetched.text();
                        if (fetched.binary()) {
                            binary[0]++;
                        }

                        // Unknown tree sizes are re-checked on the fetched content (JSON 50 KB, others max-file-bytes).
                        if (source != null && policy.withinSize(file.path(),
                                (long) source.getBytes(StandardCharsets.UTF_8).length)) {

                            ChunkResult result = fileChunker.chunk(
                                    file.path(),
                                    source
                            );

                            // a generated or minified file gives no chunks; counted, never listed
                            if (result.chunks().isEmpty() && policy.skipsContent(file.path(), source)) {
                                contentSkipped[0]++;
                            }

                            allChunks.addAll(result.chunks());
                            allSymbols.addAll(result.symbols());
                        }

                        processed[0]++;

                        indexingService.updateProgress(
                                jobId,
                                processed[0]
                        );

                        debugDelay();
                    });

            if (binary[0] > 0) {
                indexingService.setSkippedBinary(jobId, binary[0]);
                log.info("Job {}: {} binary file(s) skipped", jobId, binary[0]);
            }
            if (contentSkipped[0] > 0) {
                log.info("Job {}: {} generated or minified file(s) skipped", jobId, contentSkipped[0]);
            }

            // Generate OpenAI embeddings.
            indexingService.setPhase(
                    jobId,
                    IndexPhase.EMBEDDING
            );

            // Reuse stored vectors of this repository (same model, same content hash); embed only the
            // misses, after reserving their estimated tokens on the user's daily indexing budget.
            ChunkEmbedder.Run run = new ChunkEmbedder.Run(repo.getId(), userId, embeddingModelName);
            List<EmbeddedChunk> embedded =
                    embedder.embedAll(allChunks, run);
            indexingService.setEmbeddingStats(jobId, run.reused(), run.embedded(), run.tokens());

            // Save new repository index atomically.
            indexingService.setPhase(
                    jobId,
                    IndexPhase.SAVING
            );

            chunkStore.replaceRepoIndex(
                    repo.getId(),
                    commitSha,
                    embeddingModelName,
                    embedded,
                    allSymbols
            );

            // Mark indexing as completed.
            indexingService.markDone(
                    jobId,
                    embedded.size(),
                    commitSha
            );

            log.info(
                    "Job {} done: {} files, {} chunks ({} reused, {} embedded, {} tokens), {} symbols in {} ms",
                    jobId,
                    files.size(),
                    embedded.size(),
                    run.reused(),
                    run.embedded(),
                    run.tokens(),
                    allSymbols.size(),
                    System.currentTimeMillis() - started
            );

        } catch (Exception e) {

            log.error("Job {} failed", jobId, e);

            if (job.isWebhookTriggered()) {
                // The previous index is intact; keep the repository READY.
                indexingService.markJobFailedKeepRepo(jobId, safeMessage(e));
            } else if (hasCompletePreviousIndex(job.getRepoId())) {
                // A failed RE-index leaves the previous index untouched (it is replaced only in the final
                // transaction), so the repository goes back to READY; the job keeps the safe reason for the UI.
                indexingService.markJobFailedRestoreReady(jobId, safeMessage(e));
            } else {
                indexingService.markFailed(
                        jobId,
                        safeMessage(e)
                );
            }
        }
    }

    /** The repository was indexed before (lastIndexedSha) and its chunks are still there. Never throws. */
    private boolean hasCompletePreviousIndex(Long repoId) {
        try {
            Repo r = repoRepository.findById(repoId).orElse(null);
            return r != null && r.getLastIndexedSha() != null && !r.getLastIndexedSha().isBlank()
                    && chunkStore.countIndexedFiles(repoId) > 0;
        } catch (RuntimeException e) {
            log.warn("Could not check the previous index of repository {}: {}", repoId, e.getClass().getSimpleName());
            return false;
        }
    }

    private void debugDelay() {

        if (props.debugDelayMs() > 0) {

            try {
                Thread.sleep(props.debugDelayMs());

            } catch (InterruptedException ie) {

                Thread.currentThread().interrupt();

                throw new IllegalStateException(
                        "Indexing interrupted",
                        ie
                );
            }
        }
    }

    private static String safeMessage(Exception e) {

        if (e instanceof ApiException api) {
            return api.getCode() + ": " + api.getMessage();
        }

        return e.getClass().getSimpleName()
                + " (see server logs for details)";
    }
}
