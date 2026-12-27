
package in.CodeSentinel.CodeSentinel_AI.indexing;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.github.GitHubClient;
import in.CodeSentinel.CodeSentinel_AI.github.GitHubTree;
import in.CodeSentinel.CodeSentinel_AI.github.GitHubTreeEntry;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.*;
import in.CodeSentinel.CodeSentinel_AI.repos.Repo;
import in.CodeSentinel.CodeSentinel_AI.repos.RepoRepository;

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
    /** Part 11: webhook jobs re-index only changed files (null = always full). */
    private final IncrementalIndexer incremental;
    /** Which files are indexed and in which order (shared with {@link IncrementalIndexer}). */
    private final IndexableFiles policy;
    /** Java AST, Markdown sections or line windows, by {@link #policy}. */
    private final FileChunker fileChunker;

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

            // Part 11: a webhook job first tries to re-index only the changed files.
            if (job.isIncremental() && incremental != null) {
                if (incremental.run(job, repo)) {
                    return;
                }
                indexingService.switchToFull(jobId);
                log.info("Job {}: diff not usable; re-indexing all files", jobId);
            }

            Long userId = job.getUserId();
            String fullName = repo.getFullName();

            // Fetch latest commit from GitHub.
            String commitSha = gitHub.getBranchHeadSha(
                    userId,
                    fullName,
                    repo.getDefaultBranch()
            );

            // Fetch repository file tree.
            GitHubTree tree = gitHub.getTree(
                    userId,
                    fullName,
                    commitSha
            );

            // Never replace a complete index with a partial tree.
            if (tree.truncated()) {
                throw new IllegalStateException(
                        "GitHub tree was truncated. Refusing to save a partial repository index."
                );
            }

            // Select indexable files (shared IndexableFiles policy) within the size limit, README/docs first, then
            // src/main, then build/config, then the rest; then apply the max-files cap and record what it skipped.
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
            indexingService.setSkippedFiles(jobId, skipped);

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

            int processed = 0;

            for (GitHubTreeEntry file : files) {

                String source = gitHub.getBlobText(
                        userId,
                        fullName,
                        file.sha()
                );

                // Unknown tree sizes are re-checked on the fetched content (JSON 50 KB, others max-file-bytes).
                if (source != null && policy.withinSize(file.path(),
                        (long) source.getBytes(StandardCharsets.UTF_8).length)) {

                    ChunkResult result = fileChunker.chunk(
                            file.path(),
                            source
                    );

                    allChunks.addAll(result.chunks());
                    allSymbols.addAll(result.symbols());
                }

                processed++;

                indexingService.updateProgress(
                        jobId,
                        processed
                );

                debugDelay();
            }

            // Generate OpenAI embeddings.
            indexingService.setPhase(
                    jobId,
                    IndexPhase.EMBEDDING
            );

            List<EmbeddedChunk> embedded =
                    embedder.embedAll(allChunks);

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
                    "Job {} done: {} files, {} chunks, {} symbols in {} ms",
                    jobId,
                    files.size(),
                    embedded.size(),
                    allSymbols.size(),
                    System.currentTimeMillis() - started
            );

        } catch (Exception e) {

            log.error("Job {} failed", jobId, e);

            if (job.isWebhookTriggered()) {
                // Part 11: the previous index is intact; keep the repository READY.
                indexingService.markJobFailedKeepRepo(jobId, safeMessage(e));
            } else {
                indexingService.markFailed(
                        jobId,
                        safeMessage(e)
                );
            }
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
