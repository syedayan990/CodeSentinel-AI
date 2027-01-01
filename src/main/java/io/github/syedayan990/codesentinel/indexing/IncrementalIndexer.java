package io.github.syedayan990.codesentinel.indexing;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.github.GitHubClient;
import io.github.syedayan990.codesentinel.github.GitHubCompare;
import io.github.syedayan990.codesentinel.github.GitHubCompareFile;
import io.github.syedayan990.codesentinel.github.GitHubRetrier;
import io.github.syedayan990.codesentinel.indexing.chunking.ChunkResult;
import io.github.syedayan990.codesentinel.indexing.chunking.CodeChunk;
import io.github.syedayan990.codesentinel.indexing.chunking.EmbeddedChunk;
import io.github.syedayan990.codesentinel.indexing.chunking.JavaAstChunker;
import io.github.syedayan990.codesentinel.indexing.chunking.SymbolEntry;
import io.github.syedayan990.codesentinel.repos.Repo;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Re-indexes only indexable files ({@link IndexableFiles}) changed between the indexed commit
 * and the current branch head.
 * <p>
 * The diff is calculated from the actual indexed commit rather than
 * relying on the commits included in a push webhook payload.
 * <p>
 * If the diff is incomplete, unsafe or exceeds configured limits,
 * the caller must perform a full repository re-index.
 */
@Component
public class IncrementalIndexer {

    private static final Logger log =
            LoggerFactory.getLogger(IncrementalIndexer.class);

    private final IndexingService indexingService;
    private final GitHubClient gitHub;
    private final JavaAstChunker chunker;
    private final ChunkEmbedder embedder;
    private final ChunkStore chunkStore;
    private final IndexingProperties props;
    private final String embeddingModelName;
    /** Which files are indexed (shared with {@link RepoIndexer}). */
    private final IndexableFiles policy;
    private final FileChunker fileChunker;
    /** Retries rate-limited / transient GitHub responses (one session per job). */
    private final GitHubRetrier retrier;

    public IncrementalIndexer(
            IndexingService indexingService,
            GitHubClient gitHub,
            JavaAstChunker chunker,
            ChunkEmbedder embedder,
            ChunkStore chunkStore,
            IndexingProperties props,
            @Value("${spring.ai.openai.embedding.model}") String embeddingModelName
    ) {
        this.indexingService = indexingService;
        this.gitHub = gitHub;
        this.chunker = chunker;
        this.embedder = embedder;
        this.chunkStore = chunkStore;
        this.props = props;
        this.embeddingModelName = embeddingModelName;
        this.policy = IndexableFiles.of(props);
        this.fileChunker = new FileChunker(policy, chunker);
        this.retrier = RepoIndexer.retrierFor(props);
    }

    /**
     * What a GitHub compare response means for the index.
     */
    record Plan(
            List<GitHubCompareFile> toIndex,
            List<String> touchedPaths
    ) {
    }

    /**
     * @return true when incremental indexing succeeds;
     * false when a full re-index must run instead.
     */
    public boolean run(IndexJob job, Repo repo) {

        Long jobId = job.getId();
        Long userId = job.getUserId();

        String fullName = repo.getFullName();
        long started = System.currentTimeMillis();

        // Read the commit that is currently indexed.
        String base = repo.getLastIndexedSha();

        if (base == null || base.isBlank()) {
            log.info(
                    "Job {}: no indexed commit found; full index required",
                    jobId
            );
            return false;
        }

        // One retry session (shared rate-limit gate + wait budget) for this job's GitHub calls
        GitHubRetrier.Session github = retrier.session();

        // Get the latest branch head.
        String head = github.call(() -> gitHub.getBranchHeadSha(
                userId,
                fullName,
                repo.getDefaultBranch()
        ));

        if (head == null || head.isBlank()) {
            log.info(
                    "Job {}: branch head unavailable; full index required",
                    jobId
            );
            return false;
        }

        // Nothing changed.
        if (head.equalsIgnoreCase(base)) {

            indexingService.setPlan(jobId, 0, head);
            indexingService.markDone(jobId, 0, head);

            log.info(
                    "Job {}: {} already indexed at {}; nothing to do",
                    jobId,
                    fullName,
                    head
            );

            return true;
        }

        // Compare the indexed commit with the current branch head.
        GitHubCompare compare;

        try {

            compare = github.call(() -> gitHub.compareCommits(
                    userId,
                    fullName,
                    base,
                    head
            ));

        } catch (ApiException e) {

            // Error classification will be refined after reviewing ApiException.
            log.info(
                    "Job {}: GitHub compare failed ({}); full index required",
                    jobId,
                    e.getCode()
            );

            return false;
        }

        if (compare == null || !"ahead".equals(compare.status())) {

            log.info(
                    "Job {}: unsafe or non-ahead history; full index required",
                    jobId
            );

            return false;
        }

        // GitHub Compare API may truncate the changed-file list at 300.
        if (compare.files().size() >= GitHubCompare.MAX_FILES) {

            log.info(
                    "Job {}: compare returned {} or more files; full index required",
                    jobId,
                    GitHubCompare.MAX_FILES
            );

            return false;
        }

        // Build a safe indexing plan.
        Plan plan;

        try {

            plan = plan(compare.files(), policy);

        } catch (IllegalArgumentException e) {

            log.info(
                    "Job {}: incomplete or unsupported compare response; full index required",
                    jobId
            );

            return false;
        }

        /*
         * Correct max-files calculation:
         *
         * Existing indexed files
         * - Existing files being replaced/deleted
         * + Files that may be indexed by this diff
         *
         * This is a conservative upper bound because some changed files
         * may later be skipped by the max-file-bytes filter.
         */
        int existingFiles =
                chunkStore.countIndexedFiles(repo.getId());

        int existingTouchedFiles =
                chunkStore.countIndexedFiles(
                        repo.getId(),
                        plan.touchedPaths()
                );

        long projectedFileCount =
                (long) existingFiles
                        - existingTouchedFiles
                        + plan.toIndex().size();

        if (projectedFileCount > props.maxFiles()) {

            log.info(
                    "Job {}: projected file count {} exceeds max-files {}; full index required",
                    jobId,
                    projectedFileCount,
                    props.maxFiles()
            );

            return false;
        }

        indexingService.setPlan(
                jobId,
                plan.toIndex().size(),
                head
        );

        log.info(
                "Job {}: incremental {}@{}..{}: {} file(s) to process, {} path(s) touched",
                jobId,
                fullName,
                abbrev(base),
                abbrev(head),
                plan.toIndex().size(),
                plan.touchedPaths().size()
        );

        List<CodeChunk> chunks = new ArrayList<>();
        List<SymbolEntry> symbols = new ArrayList<>();

        Set<String> indexedPaths = new LinkedHashSet<>();

        int[] processed = {0};
        int[] binary = {0};
        int[] contentSkipped = {0};

        // Fetch and process changed indexable files (bounded concurrency + retry, results in plan order;
        // A binary file is not retained and is counted).
        BlobFetcher.fetchInOrder(plan.toIndex(), props.fetchConcurrency(),
                file -> github.call(() -> gitHub.getBlobText(userId, fullName, file.sha())),
                (file, fetched) -> {

                    String source = fetched.text();
                    if (fetched.binary()) {
                        binary[0]++;
                    }

                    if (source != null && policy.withinSize(file.filename(),
                            (long) source.getBytes(StandardCharsets.UTF_8).length)) {

                        ChunkResult result = fileChunker.chunk(
                                file.filename(),
                                source
                        );

                        // a generated or minified file gives no chunks; counted, never listed
                        if (result.chunks().isEmpty() && policy.skipsContent(file.filename(), source)) {
                            contentSkipped[0]++;
                        }

                        chunks.addAll(result.chunks());
                        symbols.addAll(result.symbols());

                        indexedPaths.add(file.filename());

                    }

                    // Oversized and binary files are not retained in the index.
                    processed[0]++;

                    indexingService.updateProgress(
                            jobId,
                            processed[0]
                    );
                });

        if (binary[0] > 0) {
            indexingService.setSkippedBinary(jobId, binary[0]);
        }
        if (contentSkipped[0] > 0) {
            log.info("Job {}: {} generated or minified file(s) skipped", jobId, contentSkipped[0]);
        }

        // Do not call the embedding provider for an empty chunk list.
        List<EmbeddedChunk> embedded = List.of();
        // The touched files' old chunks are still stored here, so unchanged chunks reuse their vectors
        ChunkEmbedder.Run run = new ChunkEmbedder.Run(repo.getId(), userId, embeddingModelName);

        if (!chunks.isEmpty()) {

            indexingService.setPhase(
                    jobId,
                    IndexPhase.EMBEDDING
            );

            embedded = embedder.embedAll(chunks, run);
            indexingService.setEmbeddingStats(jobId, run.reused(), run.embedded(), run.tokens());
        }

        indexingService.setPhase(
                jobId,
                IndexPhase.SAVING
        );

        /*
         * Replace only touched paths.
         *
         * Unchanged chunks are retained and their commit SHA is
         * advanced by ChunkStore.replaceFiles().
         */
        chunkStore.replaceFiles(
                repo.getId(),
                head,
                embeddingModelName,
                plan.touchedPaths(),
                embedded,
                symbols
        );

        // Count touched paths that do not remain indexed.
        int removed = (int) plan.touchedPaths()
                .stream()
                .filter(path -> !indexedPaths.contains(path))
                .count();

        indexingService.setRemovedFiles(
                jobId,
                removed
        );

        indexingService.markDone(
                jobId,
                embedded.size(),
                head
        );

        log.info(
                "Job {} done (incremental): {} file(s) indexed, {} removed, {} chunks ({} reused, {} embedded, {} tokens) in {} ms",
                jobId,
                indexedPaths.size(),
                removed,
                embedded.size(),
                run.reused(),
                run.embedded(),
                run.tokens(),
                System.currentTimeMillis() - started
        );

        return true;
    }

    /**
     * Creates the incremental indexing plan.
     * <p>
     * Changed, added and copied indexable files are indexed.
     * Removed indexable files are deleted from the index.
     * Renamed indexable files remove the old path and index the new path.
     * <p>
     * Unknown or incomplete statuses are rejected so that the caller
     * can safely perform a full re-index.
     */
    static Plan plan(List<GitHubCompareFile> files) {
        return plan(files, new IndexableFiles(false, Long.MAX_VALUE));
    }

    /** {@link #plan(List)} with the configured {@link IndexableFiles} policy (include-tests). */
    static Plan plan(List<GitHubCompareFile> files, IndexableFiles policy) {

        if (files == null) {
            throw new IllegalArgumentException(
                    "Compare file list is null"
            );
        }

        List<GitHubCompareFile> toIndex = new ArrayList<>();

        Set<String> indexPaths = new LinkedHashSet<>();
        Set<String> touchedPaths = new LinkedHashSet<>();

        for (GitHubCompareFile file : files) {

            if (file == null || file.status() == null) {
                throw new IllegalArgumentException(
                        "Invalid changed-file entry"
                );
            }

            String status = file.status();
            String filename = file.filename();

            if ("unchanged".equals(status)) {
                continue;
            }

            if (filename == null || filename.isBlank()) {
                throw new IllegalArgumentException(
                        "Changed file has no filename"
                );
            }

            switch (status) {

                case "removed" -> {

                    if (policy.isIndexable(filename)) {
                        touchedPaths.add(filename);
                    }
                }

                case "renamed" -> {

                    String previousFilename =
                            file.previousFilename();

                    if (previousFilename == null
                            || previousFilename.isBlank()) {

                        throw new IllegalArgumentException(
                                "Rename has no previous filename"
                        );
                    }

                    // Remove the old indexable path.
                    if (policy.isIndexable(previousFilename)) {
                        touchedPaths.add(previousFilename);
                    }

                    // Index the new indexable path.
                    if (policy.isIndexable(filename)) {

                        requireSha(file);

                        touchedPaths.add(filename);

                        if (indexPaths.add(filename)) {
                            toIndex.add(file);
                        }
                    }
                }

                case "added", "modified", "changed", "copied" -> {

                    if (policy.isIndexable(filename)) {

                        requireSha(file);

                        touchedPaths.add(filename);

                        if (indexPaths.add(filename)) {
                            toIndex.add(file);
                        }
                    }
                }

                default -> throw new IllegalArgumentException(
                        "Unsupported GitHub file status"
                );
            }
        }

        return new Plan(
                List.copyOf(toIndex),
                List.copyOf(touchedPaths)
        );
    }

    private static void requireSha(GitHubCompareFile file) {

        if (file.sha() == null || file.sha().isBlank()) {
            throw new IllegalArgumentException(
                    "Changed file has no blob SHA"
            );
        }
    }

    private static String abbrev(String sha) {
        return sha.length() > 7
                ? sha.substring(0, 7)
                : sha;
    }
}