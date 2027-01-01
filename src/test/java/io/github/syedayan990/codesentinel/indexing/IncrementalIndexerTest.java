package io.github.syedayan990.codesentinel.indexing;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.github.GitHubClient;
import io.github.syedayan990.codesentinel.github.GitHubCompare;
import io.github.syedayan990.codesentinel.github.GitHubCompareFile;
import io.github.syedayan990.codesentinel.indexing.chunking.ChunkResult;
import io.github.syedayan990.codesentinel.indexing.chunking.CodeChunk;
import io.github.syedayan990.codesentinel.indexing.chunking.EmbeddedChunk;
import io.github.syedayan990.codesentinel.indexing.chunking.JavaAstChunker;
import io.github.syedayan990.codesentinel.indexing.chunking.SymbolEntry;
import io.github.syedayan990.codesentinel.repos.Repo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link IncrementalIndexer#run} with GitHub, chunker, OpenAI embedder, ChunkStore and IndexingService
 * mocked. No network, database or embedding cost.
 */
@ExtendWith(MockitoExtension.class)
class IncrementalIndexerTest {

    private static final long JOB = 8L;
    private static final long REPO = 1L;
    private static final long USER = 7L;
    private static final String FULL = "owner/name";
    private static final String BASE = "a".repeat(40);
    private static final String HEAD = "b".repeat(40);
    private static final String MODEL = "text-embedding-3-small";

    @Mock private IndexingService indexingService;
    @Mock private GitHubClient gitHub;
    @Mock private JavaAstChunker chunker;
    @Mock private ChunkEmbedder embedder;
    @Mock private ChunkStore chunkStore;

    private IndexJob job;
    private Repo repo;

    @BeforeEach
    void setUp() {
        job = IndexJob.incremental(REPO, USER, BASE);
        ReflectionTestUtils.setField(job, "id", JOB);
        repo = new Repo(USER, 555L, FULL, "main", false);
        ReflectionTestUtils.setField(repo, "id", REPO);
        repo.markReady(BASE);
    }

    /** maxFiles, maxFileBytes; batch 64, no debug delay. */
    private IncrementalIndexer indexer(int maxFiles, long maxFileBytes) {
        return new IncrementalIndexer(indexingService, gitHub, chunker, embedder, chunkStore,
                new IndexingProperties("q", maxFiles, maxFileBytes, 64, 0), MODEL);
    }

    private IncrementalIndexer indexer() {
        return indexer(500, 1000);
    }

    private void headIs(String head) {
        when(gitHub.getBranchHeadSha(USER, FULL, "main")).thenReturn(head);
    }

    private void compareReturns(String status, List<GitHubCompareFile> files) {
        when(gitHub.compareCommits(USER, FULL, BASE, HEAD)).thenReturn(new GitHubCompare(status, 1, 0, 1, files));
    }

    private static GitHubCompareFile file(String name, String status) {
        return new GitHubCompareFile(name, status, null, "blob-" + name);
    }

    private static CodeChunk chunk(String path) {
        return new CodeChunk(path, "java", "METHOD", "m", 1, 5, "void m(){}");
    }

    private void verifyNothingWritten() {
        verify(chunkStore, never()).replaceFiles(anyLong(), anyString(), anyString(), anyList(), anyList(), anyList());
        verify(indexingService, never()).markDone(anyLong(), anyInt(), any());
        verifyNoInteractions(embedder);
    }

    // fall back to a full index

    @Test
    void withoutAnIndexedCommitAFullIndexIsNeeded() {
        Repo neverIndexed = new Repo(USER, 555L, FULL, "main", false);
        ReflectionTestUtils.setField(neverIndexed, "id", REPO);

        assertThat(indexer().run(job, neverIndexed)).isFalse();

        verifyNoInteractions(gitHub, chunker, embedder, chunkStore, indexingService);
    }

    @Test
    void anUnknownBranchHeadFallsBack() {
        headIs(null);

        assertThat(indexer().run(job, repo)).isFalse();

        verify(gitHub, never()).compareCommits(any(), any(), any(), any());
        verifyNothingWritten();
    }

    @Test
    void aCompareErrorFallsBack() {
        headIs(HEAD);
        when(gitHub.compareCommits(USER, FULL, BASE, HEAD))
                .thenThrow(new ApiException(HttpStatus.NOT_FOUND, "GITHUB_NOT_FOUND", "gone"));

        assertThat(indexer().run(job, repo)).isFalse();

        verifyNothingWritten();
    }

    @Test
    void aMalformedCompareResponseFallsBackToAFullIndex() {
        // What GitHubClient.compareCommits now throws for a response missing status or commit counts.
        headIs(HEAD);
        when(gitHub.compareCommits(USER, FULL, BASE, HEAD))
                .thenThrow(new ApiException(HttpStatus.BAD_GATEWAY, "GITHUB_ERROR", "Could not compare commits"));

        assertThat(indexer().run(job, repo)).isFalse();

        verifyNothingWritten();
    }

    @Test
    void historyThatIsNotStrictlyAheadFallsBack() {
        // e.g. a force push: the indexed commit is no longer an ancestor of the head.
        for (String status : new String[]{"diverged", "behind", "identical", null}) {
            headIs(HEAD);
            compareReturns(status, List.of(file("src/A.java", "modified")));

            assertThat(indexer().run(job, repo)).as("status %s", status).isFalse();
        }
        verifyNothingWritten();
    }

    @Test
    void aPossiblyTruncatedFileListFallsBack() {
        headIs(HEAD);
        List<GitHubCompareFile> many = new ArrayList<>();
        for (int i = 0; i < GitHubCompare.MAX_FILES; i++) {
            many.add(file("src/F" + i + ".java", "modified"));
        }
        compareReturns("ahead", many);

        assertThat(indexer().run(job, repo)).isFalse();

        verifyNothingWritten();
    }

    @Test
    void anUnsupportedCompareEntryFallsBack() {
        headIs(HEAD);
        compareReturns("ahead", List.of(file("src/A.java", "mystery")));

        assertThat(indexer().run(job, repo)).isFalse();

        verifyNothingWritten();
    }

    @Test
    void exceedingMaxFilesAfterTheDiffFallsBack() {
        headIs(HEAD);
        compareReturns("ahead", List.of(file("src/New.java", "added")));
        when(chunkStore.countIndexedFiles(REPO)).thenReturn(2);
        when(chunkStore.countIndexedFiles(REPO, List.of("src/New.java"))).thenReturn(0);

        assertThat(indexer(2, 1000).run(job, repo)).isFalse();

        verify(gitHub, never()).getBlobText(anyLong(), anyString(), anyString());
        verifyNothingWritten();
    }

    @Test
    void aModifiedFileIsNotCountedTwiceAgainstMaxFiles() {
        headIs(HEAD);
        compareReturns("ahead", List.of(file("src/A.java", "modified")));
        when(chunkStore.countIndexedFiles(REPO)).thenReturn(2);
        when(chunkStore.countIndexedFiles(REPO, List.of("src/A.java"))).thenReturn(1);
        when(gitHub.getBlobText(USER, FULL, "blob-src/A.java")).thenReturn("class A {}");
        when(chunker.chunk("src/A.java", "class A {}")).thenReturn(new ChunkResult(List.of(chunk("src/A.java")), List.of()));
        when(embedder.embedAll(anyList(), any())).thenAnswer(inv -> List.of(new EmbeddedChunk(chunk("src/A.java"), "h", new float[]{1f})));

        assertThat(indexer(2, 1000).run(job, repo)).isTrue();
    }

    @Test
    void anAlreadyIndexedHeadCompletesTheJobWithoutAnyWork() {
        headIs(BASE.toUpperCase());

        assertThat(indexer().run(job, repo)).isTrue();

        verify(indexingService).setPlan(JOB, 0, BASE.toUpperCase());
        verify(indexingService).markDone(JOB, 0, BASE.toUpperCase());
        verify(gitHub, never()).compareCommits(any(), any(), any(), any());
        verifyNoInteractions(chunker, embedder, chunkStore);
    }

    @Test
    void aPushWithoutIndexableChangesAdvancesTheCommitWithoutCallingTheEmbedder() {
        // A non-indexable file (an image) is the only change.
        headIs(HEAD);
        compareReturns("ahead", List.of(file("docs/logo.png", "modified")));

        assertThat(indexer().run(job, repo)).isTrue();

        verify(chunkStore).replaceFiles(REPO, HEAD, MODEL, List.of(), List.of(), List.of());
        verify(indexingService).setRemovedFiles(JOB, 0);
        verify(indexingService).markDone(JOB, 0, HEAD);
        verify(indexingService, never()).setPhase(JOB, IndexPhase.EMBEDDING);
        verifyNoInteractions(embedder, chunker);
    }

    @Test
    void aReadmeOnlyPushReindexesTheReadmeAsDocChunksWithoutTheJavaChunker() {
        headIs(HEAD);
        compareReturns("ahead", List.of(file("README.md", "modified")));
        when(chunkStore.countIndexedFiles(REPO)).thenReturn(5);
        when(chunkStore.countIndexedFiles(REPO, List.of("README.md"))).thenReturn(1);
        when(gitHub.getBlobText(USER, FULL, "blob-README.md")).thenReturn("# Demo\nA demo app.\n\n## Setup\nRun it.\n");
        List<List<CodeChunk>> embeddedInput = new ArrayList<>();
        when(embedder.embedAll(anyList(), any())).thenAnswer(inv -> {
            List<CodeChunk> in = inv.getArgument(0);
            embeddedInput.add(in);
            return in.stream().map(c -> new EmbeddedChunk(c, "h", new float[]{1f})).toList();
        });

        assertThat(indexer().run(job, repo)).isTrue();

        assertThat(embeddedInput).hasSize(1);
        assertThat(embeddedInput.get(0)).extracting(CodeChunk::chunkType).containsOnly("DOC");
        assertThat(embeddedInput.get(0)).extracting(CodeChunk::startLine).containsExactly(1, 4);
        verify(chunkStore).replaceFiles(anyLong(), anyString(), anyString(), anyList(), anyList(), anyList());
        verify(indexingService).markDone(JOB, 2, HEAD);
        verifyNoInteractions(chunker);
    }

    @Test
    void aPushUsesTheSameRulesForNewLanguagesAsTheFullIndex() {
        headIs(HEAD);
        compareReturns("ahead", List.of(file("app/main.py", "modified"),
                file("frontend/node_modules/x/index.js", "modified")));
        when(chunkStore.countIndexedFiles(REPO)).thenReturn(5);
        when(chunkStore.countIndexedFiles(REPO, List.of("app/main.py"))).thenReturn(1);
        when(gitHub.getBlobText(USER, FULL, "blob-app/main.py")).thenReturn("def main():\n    return 1\n");
        List<List<CodeChunk>> embeddedInput = new ArrayList<>();
        when(embedder.embedAll(anyList(), any())).thenAnswer(inv -> {
            List<CodeChunk> in = inv.getArgument(0);
            embeddedInput.add(in);
            return in.stream().map(c -> new EmbeddedChunk(c, "h", new float[]{1f})).toList();
        });

        assertThat(indexer().run(job, repo)).isTrue();

        assertThat(embeddedInput).hasSize(1);
        assertThat(embeddedInput.get(0)).extracting(CodeChunk::filePath).containsOnly("app/main.py");
        assertThat(embeddedInput.get(0)).extracting(CodeChunk::language).containsOnly("python");
        verify(gitHub, never()).getBlobText(USER, FULL, "blob-frontend/node_modules/x/index.js");
        verifyNoInteractions(chunker);
    }

    @Test
    void changedFilesAreReindexedAndDeletedOrRenamedPathsRemovedInOneSave() {
        headIs(HEAD);
        compareReturns("ahead", List.of(
                file("src/A.java", "modified"),
                file("src/C.java", "removed"),
                new GitHubCompareFile("src/New.java", "renamed", "src/Old.java", "blob-new"),
                file("docs/logo.png", "modified")));   // not indexable
        when(chunkStore.countIndexedFiles(REPO)).thenReturn(10);
        when(chunkStore.countIndexedFiles(REPO, List.of("src/A.java", "src/C.java", "src/Old.java", "src/New.java")))
                .thenReturn(3);
        when(gitHub.getBlobText(USER, FULL, "blob-src/A.java")).thenReturn("class A {}");
        when(gitHub.getBlobText(USER, FULL, "blob-new")).thenReturn("class New {}");
        SymbolEntry symA = new SymbolEntry("A", "CLASS", null, "src/A.java", 1, "class A");
        when(chunker.chunk("src/A.java", "class A {}")).thenReturn(new ChunkResult(List.of(chunk("src/A.java")), List.of(symA)));
        when(chunker.chunk("src/New.java", "class New {}")).thenReturn(new ChunkResult(List.of(chunk("src/New.java")), List.of()));
        List<EmbeddedChunk> embedded = List.of(
                new EmbeddedChunk(chunk("src/A.java"), "h1", new float[]{1f}),
                new EmbeddedChunk(chunk("src/New.java"), "h2", new float[]{2f}));
        when(embedder.embedAll(eq(List.of(chunk("src/A.java"), chunk("src/New.java"))), any())).thenReturn(embedded);

        assertThat(indexer().run(job, repo)).isTrue();

        InOrder order = inOrder(indexingService, embedder, chunkStore);
        order.verify(indexingService).setPlan(JOB, 2, HEAD);
        order.verify(indexingService).setPhase(JOB, IndexPhase.EMBEDDING);
        order.verify(embedder).embedAll(anyList(), any());
        order.verify(indexingService).setPhase(JOB, IndexPhase.SAVING);
        order.verify(chunkStore).replaceFiles(REPO, HEAD, MODEL,
                List.of("src/A.java", "src/C.java", "src/Old.java", "src/New.java"), embedded, List.of(symA));
        order.verify(indexingService).setRemovedFiles(JOB, 2); // C.java deleted, Old.java renamed away
        order.verify(indexingService).markDone(JOB, 2, HEAD);
        verify(indexingService).updateProgress(JOB, 1);
        verify(indexingService).updateProgress(JOB, 2);
    }

    @Test
    void onlyDeletionsNeverCallTheEmbedder() {
        headIs(HEAD);
        compareReturns("ahead", List.of(file("src/C.java", "removed")));
        when(chunkStore.countIndexedFiles(REPO)).thenReturn(5);
        when(chunkStore.countIndexedFiles(REPO, List.of("src/C.java"))).thenReturn(1);

        assertThat(indexer().run(job, repo)).isTrue();

        verify(chunkStore).replaceFiles(REPO, HEAD, MODEL, List.of("src/C.java"), List.of(), List.of());
        verify(indexingService).setRemovedFiles(JOB, 1);
        verify(indexingService).markDone(JOB, 0, HEAD);
        verifyNoInteractions(embedder);
    }

    @Test
    void aFileThatBecameBinaryIsRemovedCountedAndNotEmbedded() {
        // fetch retries
        headIs(HEAD);
        compareReturns("ahead", List.of(file("src/Data.java", "modified")));
        when(chunkStore.countIndexedFiles(REPO)).thenReturn(5);
        when(chunkStore.countIndexedFiles(REPO, List.of("src/Data.java"))).thenReturn(1);
        when(gitHub.getBlobText(USER, FULL, "blob-src/Data.java"))
                .thenThrow(new io.github.syedayan990.codesentinel.github.BinaryBlobException());

        assertThat(indexer().run(job, repo)).isTrue();

        verify(indexingService).setSkippedBinary(JOB, 1);
        verify(chunkStore).replaceFiles(REPO, HEAD, MODEL, List.of("src/Data.java"), List.of(), List.of());
        verify(indexingService).setRemovedFiles(JOB, 1);
        verifyNoInteractions(chunker, embedder);
    }

    @Test
    void aFileThatGrewTooLargeIsRemovedAndNotEmbedded() {
        headIs(HEAD);
        compareReturns("ahead", List.of(file("src/Big.java", "modified")));
        when(chunkStore.countIndexedFiles(REPO)).thenReturn(5);
        when(chunkStore.countIndexedFiles(REPO, List.of("src/Big.java"))).thenReturn(1);
        when(gitHub.getBlobText(USER, FULL, "blob-src/Big.java")).thenReturn("x".repeat(11));

        assertThat(indexer(500, 10).run(job, repo)).isTrue();

        verify(chunkStore).replaceFiles(REPO, HEAD, MODEL, List.of("src/Big.java"), List.of(), List.of());
        verify(indexingService).setRemovedFiles(JOB, 1);
        verify(indexingService).updateProgress(JOB, 1);
        verifyNoInteractions(chunker, embedder);
    }

    @Test
    void aChangedFileThatYieldsNoChunksDoesNotCallTheEmbedder() {
        headIs(HEAD);
        compareReturns("ahead", List.of(file("src/Empty.java", "modified")));
        when(chunkStore.countIndexedFiles(REPO)).thenReturn(5);
        when(chunkStore.countIndexedFiles(REPO, List.of("src/Empty.java"))).thenReturn(1);
        when(gitHub.getBlobText(USER, FULL, "blob-src/Empty.java")).thenReturn("   ");
        when(chunker.chunk("src/Empty.java", "   ")).thenReturn(new ChunkResult(List.of(), List.of()));

        assertThat(indexer().run(job, repo)).isTrue();

        verify(chunkStore).replaceFiles(REPO, HEAD, MODEL, List.of("src/Empty.java"), List.of(), List.of());
        verify(indexingService).setRemovedFiles(JOB, 0); // processed, so not counted as removed
        verifyNoInteractions(embedder);
    }

    @Test
    void anEmbeddingFailurePropagatesBeforeAnythingIsSaved() {
        headIs(HEAD);
        compareReturns("ahead", List.of(file("src/A.java", "modified")));
        when(chunkStore.countIndexedFiles(REPO)).thenReturn(5);
        when(chunkStore.countIndexedFiles(REPO, List.of("src/A.java"))).thenReturn(1);
        when(gitHub.getBlobText(USER, FULL, "blob-src/A.java")).thenReturn("class A {}");
        when(chunker.chunk("src/A.java", "class A {}")).thenReturn(new ChunkResult(List.of(chunk("src/A.java")), List.of()));
        when(embedder.embedAll(anyList(), any())).thenThrow(new IllegalStateException("provider down"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> indexer().run(job, repo))
                .isInstanceOf(IllegalStateException.class);

        verify(chunkStore, never()).replaceFiles(anyLong(), anyString(), anyString(), anyList(), anyList(), anyList());
        verify(indexingService, never()).markDone(anyLong(), anyInt(), any());
    }

    @Test
    void aChangedPythonFileReplacesItsSymbolsAndADeletedGoFileLosesItsOwn() {
        headIs(HEAD);
        compareReturns("ahead", List.of(file("app/cart.py", "modified"), file("internal/server.go", "removed")));
        when(chunkStore.countIndexedFiles(REPO)).thenReturn(5);
        when(chunkStore.countIndexedFiles(REPO, List.of("app/cart.py", "internal/server.go"))).thenReturn(2);
        when(gitHub.getBlobText(USER, FULL, "blob-app/cart.py")).thenReturn("def get_total(items):\n    return 1\n");
        when(embedder.embedAll(anyList(), any()))
                .thenAnswer(inv -> inv.<List<CodeChunk>>getArgument(0).stream()
                        .map(c -> new EmbeddedChunk(c, "h", new float[]{1f})).toList());

        assertThat(indexer().run(job, repo)).isTrue();

        // both paths are touched, so the store deletes their old symbols; only the Python file brings new ones
        verify(chunkStore).replaceFiles(eq(REPO), eq(HEAD), eq(MODEL), eq(List.of("app/cart.py", "internal/server.go")),
                anyList(), eq(List.of(new SymbolEntry("get_total", "FUNCTION", null, "app/cart.py", 1,
                        "def get_total(items)"))));
        verify(indexingService).setRemovedFiles(JOB, 1);
        verifyNoInteractions(chunker);
    }
}
