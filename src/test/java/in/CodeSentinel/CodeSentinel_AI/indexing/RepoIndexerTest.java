package in.CodeSentinel.CodeSentinel_AI.indexing;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.github.GitHubClient;
import in.CodeSentinel.CodeSentinel_AI.github.GitHubTree;
import in.CodeSentinel.CodeSentinel_AI.github.GitHubTreeEntry;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.ChunkResult;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.CodeChunk;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.EmbeddedChunk;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.JavaAstChunker;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.SymbolEntry;
import in.CodeSentinel.CodeSentinel_AI.repos.Repo;
import in.CodeSentinel.CodeSentinel_AI.repos.RepoRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * RepoIndexer pipeline with GitHub, chunker, OpenAI embedder and ChunkStore
 * all mocked. No network or database access.
 */
@ExtendWith(MockitoExtension.class)
class RepoIndexerTest {

    private static final long JOB = 10L;
    private static final long REPO = 1L;
    private static final long USER = 7L;
    private static final String SHA = "a".repeat(40);
    private static final String MODEL = "text-embedding-3-small";

    @Mock private IndexingService indexingService;
    @Mock private RepoRepository repoRepository;
    @Mock private GitHubClient gitHub;
    @Mock private JavaAstChunker chunker;
    @Mock private ChunkEmbedder embedder;
    @Mock private ChunkStore chunkStore;

    private RepoIndexer indexer;
    private Repo repo;

    @BeforeEach
    void setUp() {
        // maxFiles=500, maxFileBytes=1000, debugDelayMs=0 (never sleep in tests)
        IndexingProperties props = new IndexingProperties("q", 500, 1000, 64, 0);
        indexer = new RepoIndexer(indexingService, repoRepository, gitHub,
                chunker, embedder, chunkStore, props, MODEL);

        repo = new Repo(USER, 555L, "owner/name", "main", false);
        ReflectionTestUtils.setField(repo, "id", REPO);
    }

    private void jobIsRunnable() {
        IndexJob job = new IndexJob(REPO, USER);
        ReflectionTestUtils.setField(job, "id", JOB);
        job.start();
        when(indexingService.markRunning(JOB)).thenReturn(Optional.of(job));
        when(repoRepository.findById(REPO)).thenReturn(Optional.of(repo));
    }

    private static CodeChunk chunk(String path) {
        return new CodeChunk(path, "java", "METHOD", "m", 1, 5, "void m(){}");
    }

    @Test
    void skipsJobThatIsMissingOrFinished() {
        when(indexingService.markRunning(JOB)).thenReturn(Optional.empty());

        indexer.index(JOB);

        verifyNoInteractions(gitHub, chunker, embedder, chunkStore, repoRepository);
        verify(indexingService, never()).markFailed(anyLong(), any());
        verify(indexingService, never()).markDone(anyLong(), anyInt(), any());
    }

    @Test
    void happyPathFiltersFilesEmbedsAndReplacesIndex() {
        jobIsRunnable();
        when(gitHub.getBranchHeadSha(USER, "owner/name", "main")).thenReturn(SHA);
        when(gitHub.getTree(USER, "owner/name", SHA)).thenReturn(new GitHubTree(SHA, List.of(
                new GitHubTreeEntry("src/A.java", "blob", "s1", 100L),
                new GitHubTreeEntry("src/B.java", "blob", "s2", null),   // unknown size: kept
                new GitHubTreeEntry("src/Big.java", "blob", "s3", 5000L), // over maxFileBytes
                new GitHubTreeEntry("img/logo.png", "blob", "s4", 10L),   // not indexable (was README.md: now indexed)
                new GitHubTreeEntry("src/pkg.java", "tree", "s5", null)   // not a blob
        ), false));
        when(gitHub.getBlobText(USER, "owner/name", "s1")).thenReturn("class A{}");
        when(gitHub.getBlobText(USER, "owner/name", "s2")).thenReturn("class B{}");

        CodeChunk ca = chunk("src/A.java");
        CodeChunk cb = chunk("src/B.java");
        SymbolEntry sa = new SymbolEntry("A", "CLASS", null, "src/A.java", 1, "class A");
        when(chunker.chunk("src/A.java", "class A{}")).thenReturn(new ChunkResult(List.of(ca), List.of(sa)));
        when(chunker.chunk("src/B.java", "class B{}")).thenReturn(new ChunkResult(List.of(cb), List.of()));

        List<EmbeddedChunk> embedded = List.of(
                new EmbeddedChunk(ca, "h1", new float[ChunkEmbedder.DIMENSIONS]),
                new EmbeddedChunk(cb, "h2", new float[ChunkEmbedder.DIMENSIONS]));
        when(embedder.embedAll(eq(List.of(ca, cb)), any())).thenReturn(embedded);

        indexer.index(JOB);

        verify(gitHub, never()).getBlobText(USER, "owner/name", "s3");
        verify(gitHub, never()).getBlobText(USER, "owner/name", "s4");
        verify(gitHub, never()).getBlobText(USER, "owner/name", "s5");

        InOrder order = inOrder(indexingService, embedder, chunkStore);
        order.verify(indexingService).setPlan(JOB, 2, SHA);
        order.verify(indexingService).updateProgress(JOB, 1);
        order.verify(indexingService).updateProgress(JOB, 2);
        order.verify(indexingService).setPhase(JOB, IndexPhase.EMBEDDING);
        order.verify(embedder).embedAll(eq(List.of(ca, cb)), any());
        order.verify(indexingService).setPhase(JOB, IndexPhase.SAVING);
        order.verify(chunkStore).replaceRepoIndex(REPO, SHA, MODEL, embedded, List.of(sa));
        order.verify(indexingService).markDone(JOB, 2, SHA);

        verify(indexingService, never()).markFailed(anyLong(), any());
    }

    @Test
    void truncatedTreeFailsJobWithoutReplacingIndex() {
        jobIsRunnable();
        when(gitHub.getBranchHeadSha(USER, "owner/name", "main")).thenReturn(SHA);
        when(gitHub.getTree(USER, "owner/name", SHA)).thenReturn(new GitHubTree(SHA, List.of(
                new GitHubTreeEntry("src/A.java", "blob", "s1", 100L)), true));

        indexer.index(JOB);

        verify(indexingService).markFailed(JOB, "IllegalStateException (see server logs for details)");
        verifyNoInteractions(chunker, embedder, chunkStore);
        verify(indexingService, never()).markDone(anyLong(), anyInt(), any());
    }

    @Test
    void embeddingFailureKeepsExistingIndexAndMarksFailed() {
        jobIsRunnable();
        when(gitHub.getBranchHeadSha(USER, "owner/name", "main")).thenReturn(SHA);
        when(gitHub.getTree(USER, "owner/name", SHA)).thenReturn(new GitHubTree(SHA, List.of(
                new GitHubTreeEntry("src/A.java", "blob", "s1", 100L)), false));
        when(gitHub.getBlobText(USER, "owner/name", "s1")).thenReturn("class A{}");
        when(chunker.chunk(anyString(), anyString()))
                .thenReturn(new ChunkResult(List.of(chunk("src/A.java")), List.of()));
        when(embedder.embedAll(anyList(), any()))
                .thenThrow(new IllegalStateException("Embedding dimension mismatch"));

        indexer.index(JOB);

        verifyNoInteractions(chunkStore);
        verify(indexingService).markFailed(JOB, "IllegalStateException (see server logs for details)");
        verify(indexingService, never()).markDone(anyLong(), anyInt(), any());
    }

    @Test
    void apiExceptionMessageIsPersistedWithCode() {
        jobIsRunnable();
        when(gitHub.getBranchHeadSha(USER, "owner/name", "main"))
                .thenThrow(new ApiException(HttpStatus.UNAUTHORIZED, "GITHUB_TOKEN_INVALID", "Token rejected"));

        indexer.index(JOB);

        verify(indexingService).markFailed(JOB, "GITHUB_TOKEN_INVALID: Token rejected");
        verifyNoInteractions(chunkStore);
    }

    @Test
    void unexpectedExceptionMessageDoesNotLeakDetails() {
        jobIsRunnable();
        when(gitHub.getBranchHeadSha(USER, "owner/name", "main"))
                .thenThrow(new RuntimeException("secret-ish detail: Bearer xyz"));

        indexer.index(JOB);

        ArgumentCaptor<String> msg = ArgumentCaptor.forClass(String.class);
        verify(indexingService).markFailed(eq(JOB), msg.capture());
        assertThat(msg.getValue())
                .isEqualTo("RuntimeException (see server logs for details)")
                .doesNotContain("Bearer");
    }

    @Test
    void missingRepoFailsJob() {
        IndexJob job = new IndexJob(REPO, USER);
        ReflectionTestUtils.setField(job, "id", JOB);
        when(indexingService.markRunning(JOB)).thenReturn(Optional.of(job));
        when(repoRepository.findById(REPO)).thenReturn(Optional.empty());

        indexer.index(JOB);

        verify(indexingService).markFailed(JOB, "IllegalStateException (see server logs for details)");
        verifyNoInteractions(gitHub, chunkStore);
    }

    @Test
    void maxFilesLimitIsApplied() {
        IndexingProperties props = new IndexingProperties("q", 1, 1000, 64, 0);
        indexer = new RepoIndexer(indexingService, repoRepository, gitHub,
                chunker, embedder, chunkStore, props, MODEL);
        jobIsRunnable();
        when(gitHub.getBranchHeadSha(USER, "owner/name", "main")).thenReturn(SHA);
        when(gitHub.getTree(USER, "owner/name", SHA)).thenReturn(new GitHubTree(SHA, List.of(
                new GitHubTreeEntry("A.java", "blob", "s1", 1L),
                new GitHubTreeEntry("B.java", "blob", "s2", 1L)), false));
        when(gitHub.getBlobText(USER, "owner/name", "s1")).thenReturn("class A{}");
        when(chunker.chunk(anyString(), anyString()))
                .thenReturn(new ChunkResult(List.of(), List.of()));
        when(embedder.embedAll(anyList(), any())).thenReturn(List.of());

        indexer.index(JOB);

        verify(indexingService).setPlan(JOB, 1, SHA);
        verify(indexingService).setSkippedFiles(JOB, 1, List.of("B.java"));
        verify(gitHub, never()).getBlobText(USER, "owner/name", "s2");
        verify(indexingService).markDone(JOB, 0, SHA);
    }

    // ------------------------------------------------------------------ AI/RAG fix issue 2 / 11: shared policy

    @Test
    void sourceThenConfigThenDocsBeforeTheCapAndTheSkippedCountAndPathsAreRecorded() {
        // Phase J (approved order change; was docs first): maxFiles = 3 of 5 eligible. Both Java files (tier 1, two
        // modules) and the root pom.xml (tier 2) win; application.yml (tier 2) and README.md (tier 3) are skipped.
        IndexingProperties props = new IndexingProperties("q", 3, 1000, 64, 0);
        indexer = new RepoIndexer(indexingService, repoRepository, gitHub,
                chunker, embedder, chunkStore, props, MODEL);
        jobIsRunnable();
        when(gitHub.getBranchHeadSha(USER, "owner/name", "main")).thenReturn(SHA);
        when(gitHub.getTree(USER, "owner/name", SHA)).thenReturn(new GitHubTree(SHA, List.of(
                new GitHubTreeEntry("buildSrc/Tool.java", "blob", "t1", 10L),               // MAIN_SOURCES
                new GitHubTreeEntry("pom.xml", "blob", "t2", 10L),                          // BUILD_AND_CONFIG
                new GitHubTreeEntry("src/main/java/App.java", "blob", "t3", 10L),           // MAIN_SOURCES
                new GitHubTreeEntry("src/main/resources/application.yml", "blob", "t4", 10L), // BUILD_AND_CONFIG
                new GitHubTreeEntry("README.md", "blob", "t5", 10L),                        // DOCS
                new GitHubTreeEntry("src/test/java/AppTest.java", "blob", "t6", 10L),       // test: excluded
                new GitHubTreeEntry(".env", "blob", "t7", 10L),                             // never
                new GitHubTreeEntry("package-lock.json", "blob", "t8", 10L)), false));      // never
        when(gitHub.getBlobText(USER, "owner/name", "t1")).thenReturn("class Tool{}");
        when(gitHub.getBlobText(USER, "owner/name", "t3")).thenReturn("class App{}");
        when(gitHub.getBlobText(USER, "owner/name", "t2")).thenReturn("<project/>");
        when(chunker.chunk("buildSrc/Tool.java", "class Tool{}"))
                .thenReturn(new ChunkResult(List.of(chunk("buildSrc/Tool.java")), List.of()));
        when(chunker.chunk("src/main/java/App.java", "class App{}"))
                .thenReturn(new ChunkResult(List.of(chunk("src/main/java/App.java")), List.of()));
        ArgumentCaptor<List<CodeChunk>> chunks = ArgumentCaptor.forClass(List.class);
        when(embedder.embedAll(chunks.capture(), any())).thenReturn(List.of());

        indexer.index(JOB);

        for (String never : List.of("t4", "t5", "t6", "t7", "t8")) {
            verify(gitHub, never()).getBlobText(USER, "owner/name", never);
        }
        verify(indexingService).setPlan(JOB, 3, SHA);
        verify(indexingService).setSkippedFiles(JOB, 2, List.of("src/main/resources/application.yml", "README.md"));
        // the chunks keep the capped order whatever order the fetches finished in
        assertThat(chunks.getValue()).extracting(CodeChunk::filePath, CodeChunk::language, CodeChunk::chunkType)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("buildSrc/Tool.java", "java", "METHOD"),
                        org.assertj.core.groups.Tuple.tuple("src/main/java/App.java", "java", "METHOD"),
                        org.assertj.core.groups.Tuple.tuple("pom.xml", "xml", "CONFIG"));
    }

    @Test
    void includeTestsBringsTestSourcesBack() {
        IndexingProperties props = new IndexingProperties("q", 500, 1000, 64, 0, true);
        indexer = new RepoIndexer(indexingService, repoRepository, gitHub,
                chunker, embedder, chunkStore, props, MODEL);
        jobIsRunnable();
        when(gitHub.getBranchHeadSha(USER, "owner/name", "main")).thenReturn(SHA);
        when(gitHub.getTree(USER, "owner/name", SHA)).thenReturn(new GitHubTree(SHA, List.of(
                new GitHubTreeEntry("src/test/java/AppTest.java", "blob", "t6", 10L)), false));
        when(gitHub.getBlobText(USER, "owner/name", "t6")).thenReturn("class AppTest{}");
        when(chunker.chunk(anyString(), anyString())).thenReturn(new ChunkResult(List.of(), List.of()));
        when(embedder.embedAll(anyList(), any())).thenReturn(List.of());

        indexer.index(JOB);

        verify(indexingService).setPlan(JOB, 1, SHA);
        verify(indexingService).setSkippedFiles(JOB, 0, List.of());
    }

    @Test
    void aJsonFileOverFiftyKilobytesIsNotIndexedEvenWhenItsTreeSizeIsUnknown() {
        IndexingProperties props = new IndexingProperties("q", 500, 200_000, 64, 0);
        indexer = new RepoIndexer(indexingService, repoRepository, gitHub,
                chunker, embedder, chunkStore, props, MODEL);
        jobIsRunnable();
        when(gitHub.getBranchHeadSha(USER, "owner/name", "main")).thenReturn(SHA);
        when(gitHub.getTree(USER, "owner/name", SHA)).thenReturn(new GitHubTree(SHA, List.of(
                new GitHubTreeEntry("data/big.json", "blob", "j1", 60_000L),   // tree size over 50 KB
                new GitHubTreeEntry("data/unknown.json", "blob", "j2", null)), false));
        when(gitHub.getBlobText(USER, "owner/name", "j2")).thenReturn("{\"a\":\"" + "x".repeat(60_000) + "\"}");
        when(embedder.embedAll(anyList(), any())).thenReturn(List.of());

        indexer.index(JOB);

        verify(gitHub, never()).getBlobText(USER, "owner/name", "j1");
        verify(embedder).embedAll(eq(List.of()), any());
        verifyNoInteractions(chunker);
    }

    // ------------------------------------------------------------------ Part 11: incremental route

    @Mock private IncrementalIndexer incremental;

    private RepoIndexer indexerWithIncremental() {
        return new RepoIndexer(indexingService, repoRepository, gitHub, chunker, embedder, chunkStore,
                new IndexingProperties("q", 500, 1000, 64, 0), MODEL, incremental);
    }

    private IndexJob webhookJobIsRunnable() {
        IndexJob job = IndexJob.incremental(REPO, USER, SHA);
        ReflectionTestUtils.setField(job, "id", JOB);
        job.start();
        when(indexingService.markRunning(JOB)).thenReturn(Optional.of(job));
        when(repoRepository.findById(REPO)).thenReturn(Optional.of(repo));
        return job;
    }

    @Test
    void aSuccessfulIncrementalRunSkipsTheFullPipeline() {
        IndexJob job = webhookJobIsRunnable();
        when(incremental.run(job, repo)).thenReturn(true);

        indexerWithIncremental().index(JOB);

        verify(incremental).run(job, repo);
        verify(indexingService, never()).switchToFull(anyLong());
        verifyNoInteractions(gitHub, chunker, embedder, chunkStore);
        // Completion is IncrementalIndexer's job (mocked here), so RepoIndexer itself records nothing.
        verify(indexingService, never()).markDone(anyLong(), anyInt(), any());
        verify(indexingService, never()).markFailed(anyLong(), any());
        verify(indexingService, never()).markJobFailedKeepRepo(anyLong(), any());
    }

    @Test
    void anUnusableDiffSwitchesTheJobToFullAndRunsTheNormalPipeline() {
        IndexJob job = webhookJobIsRunnable();
        when(incremental.run(job, repo)).thenReturn(false);
        String head = "c".repeat(40);
        when(gitHub.getBranchHeadSha(USER, "owner/name", "main")).thenReturn(head);
        when(gitHub.getTree(USER, "owner/name", head)).thenReturn(new GitHubTree(head, List.of(
                new GitHubTreeEntry("src/A.java", "blob", "s1", 100L)), false));
        when(gitHub.getBlobText(USER, "owner/name", "s1")).thenReturn("class A{}");
        CodeChunk ca = chunk("src/A.java");
        when(chunker.chunk("src/A.java", "class A{}")).thenReturn(new ChunkResult(List.of(ca), List.of()));
        List<EmbeddedChunk> embedded = List.of(new EmbeddedChunk(ca, "h1", new float[ChunkEmbedder.DIMENSIONS]));
        when(embedder.embedAll(eq(List.of(ca)), any())).thenReturn(embedded);

        indexerWithIncremental().index(JOB);

        InOrder order = inOrder(incremental, indexingService, gitHub, chunkStore);
        order.verify(incremental).run(job, repo);
        order.verify(indexingService).switchToFull(JOB);
        order.verify(gitHub).getTree(USER, "owner/name", head);
        order.verify(chunkStore).replaceRepoIndex(REPO, head, MODEL, embedded, List.of());
        order.verify(indexingService).markDone(JOB, 1, head);
        verify(chunkStore, never()).replaceFiles(anyLong(), anyString(), anyString(), anyList(), anyList(), anyList());
        verify(indexingService, never()).markJobFailedKeepRepo(anyLong(), any());
    }

    @Test
    void aManualJobNeverAsksTheIncrementalIndexer() {
        jobIsRunnable();
        when(gitHub.getBranchHeadSha(USER, "owner/name", "main")).thenReturn(SHA);
        when(gitHub.getTree(USER, "owner/name", SHA)).thenReturn(new GitHubTree(SHA, List.of(), false));

        indexerWithIncremental().index(JOB);

        verifyNoInteractions(incremental);
        verify(indexingService, never()).switchToFull(anyLong());
        verify(indexingService).markDone(JOB, 0, SHA);
    }

    @Test
    void aFailedWebhookJobKeepsTheRepositoryReady() {
        IndexJob job = webhookJobIsRunnable();
        when(incremental.run(job, repo)).thenThrow(
                new ApiException(HttpStatus.TOO_MANY_REQUESTS, "GITHUB_RATE_LIMITED", "slow down"));

        indexerWithIncremental().index(JOB);

        verify(indexingService).markJobFailedKeepRepo(JOB, "GITHUB_RATE_LIMITED: slow down");
        verify(indexingService, never()).markFailed(anyLong(), any());
    }

    @Test
    void aWebhookJobThatFailsAfterFallingBackAlsoKeepsTheRepositoryReady() {
        IndexJob job = webhookJobIsRunnable();
        when(incremental.run(job, repo)).thenReturn(false);
        when(gitHub.getBranchHeadSha(USER, "owner/name", "main")).thenReturn(SHA);
        when(gitHub.getTree(USER, "owner/name", SHA)).thenReturn(new GitHubTree(SHA, List.of(
                new GitHubTreeEntry("src/A.java", "blob", "s1", 100L)), true));

        indexerWithIncremental().index(JOB);

        verify(indexingService).switchToFull(JOB);
        verify(indexingService).markJobFailedKeepRepo(JOB, "IllegalStateException (see server logs for details)");
        verify(indexingService, never()).markFailed(anyLong(), any());
        verifyNoInteractions(chunkStore, embedder);
    }
    // ------------------------------------------------------------------ Phase J: decision 3 (failed re-index)

    @Test
    void aFailedManualReIndexOfAnIndexedRepositoryPutsItBackToReadyAndKeepsTheReason() {
        repo.markReady(SHA);
        jobIsRunnable();
        when(chunkStore.countIndexedFiles(REPO)).thenReturn(42);
        when(gitHub.getBranchHeadSha(USER, "owner/name", "main"))
                .thenThrow(new ApiException(HttpStatus.TOO_MANY_REQUESTS, "GITHUB_RATE_LIMITED", "slow down"));

        indexer.index(JOB);

        verify(indexingService).markJobFailedRestoreReady(JOB, "GITHUB_RATE_LIMITED: slow down");
        verify(indexingService, never()).markFailed(anyLong(), any());
        verify(chunkStore, never()).replaceRepoIndex(any(), any(), any(), any(), any());
    }

    @Test
    void aFailedFirstIndexOrAnIndexWithoutChunksStaysFailed() {
        jobIsRunnable();                                           // never indexed: no lastIndexedSha
        when(gitHub.getBranchHeadSha(USER, "owner/name", "main"))
                .thenThrow(new ApiException(HttpStatus.TOO_MANY_REQUESTS, "GITHUB_RATE_LIMITED", "slow down"));
        indexer.index(JOB);
        verify(indexingService).markFailed(JOB, "GITHUB_RATE_LIMITED: slow down");
        verifyNoInteractions(chunkStore);

        repo.markReady(SHA);                                       // indexed commit, but its chunks are gone
        when(chunkStore.countIndexedFiles(REPO)).thenReturn(0);
        indexer.index(JOB);
        verify(indexingService, times(2)).markFailed(JOB, "GITHUB_RATE_LIMITED: slow down");
        verify(indexingService, never()).markJobFailedRestoreReady(anyLong(), any());
    }
}
