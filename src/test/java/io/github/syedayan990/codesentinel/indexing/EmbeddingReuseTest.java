package io.github.syedayan990.codesentinel.indexing;

import io.github.syedayan990.codesentinel.budget.BudgetUnavailableException;
import io.github.syedayan990.codesentinel.budget.RedisDailyTokenLedger;
import io.github.syedayan990.codesentinel.github.GitHubClient;
import io.github.syedayan990.codesentinel.github.GitHubCompare;
import io.github.syedayan990.codesentinel.github.GitHubCompareFile;
import io.github.syedayan990.codesentinel.github.GitHubTree;
import io.github.syedayan990.codesentinel.github.GitHubTreeEntry;
import io.github.syedayan990.codesentinel.indexing.chunking.CodeChunk;
import io.github.syedayan990.codesentinel.indexing.chunking.EmbeddedChunk;
import io.github.syedayan990.codesentinel.indexing.chunking.JavaAstChunker;
import io.github.syedayan990.codesentinel.indexing.chunking.SymbolEntry;
import io.github.syedayan990.codesentinel.repos.Repo;
import io.github.syedayan990.codesentinel.repos.RepoRepository;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Embedding reuse and the indexing budget, with a fake embedding model that COUNTS what it is sent, an
 * in-memory chunk store and an in-memory budget ledger. No OpenAI, no database, no Redis.
 */
class EmbeddingReuseTest {

    private static final String MODEL = "text-embedding-3-small";
    private static final long REPO = 1L;
    private static final long OTHER_REPO = 2L;
    private static final long USER = 7L;

    /** Counts texts and calls; a vector derived from the text; reports usage = characters / 4 unless told not to. */
    static final class CountingModel {
        final EmbeddingModel model = mock(EmbeddingModel.class);
        final List<String> sent = new ArrayList<>();
        int calls;
        boolean reportUsage = true;
        int failOnCall = -1;

        CountingModel() {
            when(model.embedForResponse(anyList())).thenAnswer(inv -> {
                calls++;
                if (calls == failOnCall) {
                    throw new IllegalStateException("provider down");
                }
                List<String> texts = inv.getArgument(0);
                sent.addAll(texts);
                List<Embedding> out = new ArrayList<>();
                int tokens = 0;
                for (int i = 0; i < texts.size(); i++) {
                    float[] v = new float[ChunkEmbedder.DIMENSIONS];
                    v[0] = texts.get(i).hashCode();
                    out.add(new Embedding(v, i));
                    tokens += texts.get(i).length() / 4;
                }
                return reportUsage
                        ? new EmbeddingResponse(out, new EmbeddingResponseMetadata(MODEL, new DefaultUsage(tokens, 0)))
                        : new EmbeddingResponse(out);
            });
        }
    }

    /** code_chunks in memory: per repository, the rows of the last write, with their model. */
    static final class MemoryStore extends ChunkStore {
        final Map<Long, List<EmbeddedChunk>> rows = new HashMap<>();
        final Map<Long, String> models = new HashMap<>();

        MemoryStore() {
            super(null);
        }

        @Override
        public void replaceRepoIndex(Long repoId, String commitSha, String embeddingModel, List<EmbeddedChunk> chunks,
                                     List<SymbolEntry> symbols) {
            rows.put(repoId, new ArrayList<>(chunks));
            models.put(repoId, embeddingModel);
        }

        @Override
        public void replaceFiles(Long repoId, String commitSha, String embeddingModel, List<String> touchedPaths,
                                 List<EmbeddedChunk> chunks, List<SymbolEntry> symbols) {
            List<EmbeddedChunk> kept = new ArrayList<>(rows.getOrDefault(repoId, List.of()).stream()
                    .filter(c -> !touchedPaths.contains(c.chunk().filePath())).toList());
            kept.addAll(chunks);
            rows.put(repoId, kept);
            models.put(repoId, embeddingModel);
        }

        @Override
        public int countIndexedFiles(Long repoId) {
            return (int) rows.getOrDefault(repoId, List.of()).stream().map(c -> c.chunk().filePath()).distinct().count();
        }

        @Override
        public int countIndexedFiles(Long repoId, List<String> filePaths) {
            return (int) rows.getOrDefault(repoId, List.of()).stream().map(c -> c.chunk().filePath()).distinct()
                    .filter(filePaths::contains).count();
        }

        @Override
        public Map<String, float[]> findReusableEmbeddings(Long repoId, String embeddingModel,
                                                           Collection<String> hashes) {
            Map<String, float[]> out = new HashMap<>();
            if (!embeddingModel.equals(models.get(repoId))) {
                return out;
            }
            for (EmbeddedChunk c : rows.getOrDefault(repoId, List.of())) {
                if (hashes.contains(c.contentHash())) {
                    out.put(c.contentHash(), c.embedding());
                }
            }
            return out;
        }
    }

    /** The ledger's Redis scripts, in memory (or down). */
    static class MemoryLedgerStore implements RedisDailyTokenLedger.Store {
        final Map<String, Long> values = new HashMap<>();
        final Map<String, Long> reservations = new HashMap<>();
        boolean down;

        @Override
        public List<Long> reserve(String usedKey, String reservationKey, long amount, long limit, long ttlMs) {
            if (down) {
                throw new IllegalStateException("redis down");
            }
            long used = values.getOrDefault(usedKey, 0L);
            if (used + amount > limit) {
                return List.of(0L, used);
            }
            values.put(usedKey, used + amount);
            reservations.put(reservationKey, amount);
            return List.of(1L, used + amount);
        }

        @Override
        public List<Long> settle(String reservationKey, String usedKey, String overageKey, long charged, long ttlMs) {
            Long amount = reservations.remove(reservationKey);
            if (amount == null) {
                return List.of(0L, 0L);
            }
            values.merge(usedKey, charged - amount, Long::sum);
            return List.of(1L, charged - amount);
        }

        @Override
        public Long get(String key) {
            if (down) {
                throw new IllegalStateException("redis down");
            }
            return values.get(key);
        }

        long usedTotal() {
            return values.values().stream().mapToLong(Long::longValue).sum();
        }
    }

    private final CountingModel provider = new CountingModel();
    private final MemoryStore store = new MemoryStore();
    private final MemoryLedgerStore ledgerStore = new MemoryLedgerStore();

    private IndexingBudget budget(long dailyLimit) {
        return new IndexingBudget(new RedisDailyTokenLedger(ledgerStore, dailyLimit, Clock.systemUTC(),
                IndexingBudget.PREFIX, Duration.ofDays(2)));
    }

    private ChunkEmbedder embedder(long dailyLimit) {
        return new ChunkEmbedder(provider.model, new IndexingProperties("q", 500, 200_000, 2, 0), store,
                budget(dailyLimit));
    }

    private static CodeChunk chunk(String path, String content) {
        return new CodeChunk(path, "yaml", "CONFIG", null, 1, 1, content);
    }

    private static final List<CodeChunk> FILES = List.of(
            chunk("a.yml", "a: 1"), chunk("b.yml", "b: 2"), chunk("c.yml", "c: 3"));

    /** Embeds like a full index job and stores the result as the repository's index. */
    private ChunkEmbedder.Run index(ChunkEmbedder e, long repo, String model, List<CodeChunk> chunks) {
        ChunkEmbedder.Run run = new ChunkEmbedder.Run(repo, USER, model);
        List<EmbeddedChunk> out = e.embedAll(chunks, run);
        store.replaceRepoIndex(repo, "sha", model, out, List.of());
        return run;
    }

    @Test
    void aSecondFullIndexOfTheSameFilesMakesNoEmbeddingCallAndCostsNothing() {
        ChunkEmbedder e = embedder(1_000_000);
        ChunkEmbedder.Run first = index(e, REPO, MODEL, FILES);
        assertThat(first.embedded()).isEqualTo(3);
        assertThat(first.reused()).isZero();
        assertThat(first.tokens()).isPositive();
        int callsAfterFirst = provider.calls;
        long chargedAfterFirst = ledgerStore.usedTotal();

        ChunkEmbedder.Run second = index(e, REPO, MODEL, FILES);

        assertThat(provider.calls).isEqualTo(callsAfterFirst);          // zero embedding calls
        assertThat(second.reused()).isEqualTo(3);
        assertThat(second.embedded()).isZero();
        assertThat(second.tokens()).isZero();
        assertThat(ledgerStore.usedTotal()).isEqualTo(chargedAfterFirst);   // reused chunks cost nothing
        assertThat(store.rows.get(REPO)).extracting(c -> c.embedding()[0])
                .containsExactly((float) FILES.get(0).embeddingText().hashCode(),
                        (float) FILES.get(1).embeddingText().hashCode(),
                        (float) FILES.get(2).embeddingText().hashCode());
    }

    @Test
    void oneChangedFileEmbedsOnlyItsChunks() {
        ChunkEmbedder e = embedder(1_000_000);
        index(e, REPO, MODEL, FILES);
        provider.sent.clear();

        List<CodeChunk> changed = List.of(FILES.get(0), chunk("b.yml", "b: 20"), FILES.get(2));
        ChunkEmbedder.Run run = index(e, REPO, MODEL, changed);

        assertThat(provider.sent).containsExactly(changed.get(1).embeddingText());
        assertThat(run.reused()).isEqualTo(2);
        assertThat(run.embedded()).isEqualTo(1);
    }

    @Test
    void aDifferentEmbeddingModelReEmbedsEverything() {
        ChunkEmbedder e = embedder(1_000_000);
        index(e, REPO, MODEL, FILES);
        provider.sent.clear();

        ChunkEmbedder.Run run = index(e, REPO, "text-embedding-3-large", FILES);

        assertThat(provider.sent).hasSize(3);
        assertThat(run.reused()).isZero();
    }

    @Test
    void vectorsAreNeverReusedAcrossRepositories() {
        ChunkEmbedder e = embedder(1_000_000);
        index(e, REPO, MODEL, FILES);
        provider.sent.clear();

        ChunkEmbedder.Run run = index(e, OTHER_REPO, MODEL, FILES);

        assertThat(provider.sent).hasSize(3);
        assertThat(run.reused()).isZero();
    }

    @Test
    void theHashIsOfTheMaskedTextSoAChangedSecretValueIsStillReusedAndNeverStored() {
        ChunkEmbedder e = embedder(1_000_000);
        CodeChunk v1 = chunk("app.yml", "aws:\n  access-key: AKIAIOSFODNN7EXAMPLE");
        CodeChunk v2 = chunk("app.yml", "aws:\n  access-key: AKIAI44QH8DHBEXAMPLE");
        index(e, REPO, MODEL, List.of(v1));
        EmbeddedChunk stored = store.rows.get(REPO).get(0);
        assertThat(stored.chunk().content()).doesNotContain("AKIAIOSFODNN7EXAMPLE");
        assertThat(stored.contentHash()).isEqualTo(ChunkEmbedder.contentHash(stored.chunk().embeddingText()));
        assertThat(provider.sent).noneMatch(t -> t.contains("AKIAIOSFODNN7EXAMPLE"));   // masked as AKIA****
        provider.sent.clear();

        ChunkEmbedder.Run run = index(e, REPO, MODEL, List.of(v2));

        assertThat(provider.sent).isEmpty();      // the masked texts are equal
        assertThat(run.reused()).isEqualTo(1);
    }

    @Test
    void equalTextsInOneJobAreEmbeddedOnce() {
        ChunkEmbedder e = embedder(1_000_000);
        ChunkEmbedder.Run run = index(e, REPO, MODEL, List.of(FILES.get(0), FILES.get(0), FILES.get(1)));
        assertThat(provider.sent).hasSize(2);
        assertThat(run.embedded()).isEqualTo(3);
        assertThat(store.rows.get(REPO)).hasSize(3);
    }

    @Test
    void theFormatVersionIsFoldedIntoTheHashOnlyOnceItIsBumped() {
        String text = "File: a.yml\n\na: 1";
        assertThat(ChunkEmbedder.EMBEDDING_FORMAT_VERSION).isEqualTo(ChunkEmbedder.INITIAL_EMBEDDING_FORMAT_VERSION);
        assertThat(ChunkEmbedder.contentHash(text)).isEqualTo(ChunkEmbedder.sha256(text));   // existing rows reusable
        assertThat(ChunkEmbedder.contentHash(text, 2)).isNotEqualTo(ChunkEmbedder.contentHash(text, 1));
    }

    // ---------------------------------------------------------------- J4: budget

    @Test
    void overBudgetBeforeEmbeddingMakesNoCallAndThrowsTheSafeReason() {
        ChunkEmbedder e = embedder(1_000);
        List<CodeChunk> big = List.of(chunk("big.yml", "x: " + "y".repeat(6_000)));

        assertThatThrownBy(() -> e.embedAll(big, new ChunkEmbedder.Run(REPO, USER, MODEL)))
                .isInstanceOf(IndexBudgetExceededException.class)
                .hasMessage(IndexBudgetExceededException.MESSAGE);
        assertThat(provider.calls).isZero();
        assertThat(ledgerStore.usedTotal()).isZero();
    }

    @Test
    void aFullyReusedJobNeedsNoBudgetAtAll() {
        ChunkEmbedder e = embedder(1_000_000);
        index(e, REPO, MODEL, FILES);
        ledgerStore.values.replaceAll((k, v) -> 1_000_000L);      // budget used up meanwhile

        ChunkEmbedder.Run run = index(e, REPO, MODEL, FILES);

        assertThat(run.reused()).isEqualTo(3);
    }

    @Test
    void redisDownFailsClosedWithoutAnyEmbeddingCall() {
        ChunkEmbedder e = embedder(1_000_000);
        ledgerStore.down = true;
        assertThatThrownBy(() -> e.embedAll(FILES, new ChunkEmbedder.Run(REPO, USER, MODEL)))
                .isInstanceOf(BudgetUnavailableException.class);
        assertThat(provider.calls).isZero();
    }

    @Test
    void theJobIsChargedTheProviderReportedTokensElseTheCharsOverThreeEstimate() {
        ChunkEmbedder e = embedder(1_000_000);
        ChunkEmbedder.Run reported = index(e, REPO, MODEL, FILES);
        long expected = FILES.stream().mapToLong(c -> c.embeddingText().length() / 4).sum();
        assertThat(reported.tokens()).isEqualTo(expected);
        assertThat(ledgerStore.usedTotal()).isEqualTo(expected);

        provider.reportUsage = false;
        ChunkEmbedder.Run estimated = index(e, OTHER_REPO, MODEL, FILES);
        long estimate = FILES.stream().mapToLong(c -> ChunkEmbedder.estimateTokens(c.embeddingText())).sum();
        assertThat(estimated.tokens()).isEqualTo(estimate);
        assertThat(estimate).isEqualTo(FILES.stream()
                .mapToLong(c -> (c.embeddingText().length() + 2) / 3).sum());   // ceil(chars / 3)
    }

    // ---------------------------------------------------------------- whole jobs

    private final IndexingService indexingService = mock(IndexingService.class);
    private final RepoRepository repoRepository = mock(RepoRepository.class);
    private final GitHubClient gitHub = mock(GitHubClient.class);
    private final JavaAstChunker chunker = mock(JavaAstChunker.class);

    private Repo indexedRepo() {
        Repo r = new Repo(USER, 555L, "owner/name", "main", false);
        ReflectionTestUtils.setField(r, "id", REPO);
        r.markReady("b".repeat(40));
        return r;
    }

    @Test
    void aFailureMidEmbeddingKeepsTheOldChunksAndTheRepositoryReady() {
        ChunkEmbedder e = embedder(1_000_000);
        index(e, REPO, MODEL, FILES);
        List<EmbeddedChunk> before = List.copyOf(store.rows.get(REPO));
        Repo repo = indexedRepo();
        IndexJob job = new IndexJob(REPO, USER);
        ReflectionTestUtils.setField(job, "id", 10L);
        when(indexingService.markRunning(10L)).thenReturn(Optional.of(job));
        when(repoRepository.findById(REPO)).thenReturn(Optional.of(repo));
        String sha = "c".repeat(40);
        when(gitHub.getBranchHeadSha(USER, "owner/name", "main")).thenReturn(sha);
        List<GitHubTreeEntry> tree = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            tree.add(new GitHubTreeEntry("conf/f" + i + ".yml", "blob", "s" + i, 10L));
            when(gitHub.getBlobText(USER, "owner/name", "s" + i)).thenReturn("k" + i + ": new");
        }
        when(gitHub.getTree(USER, "owner/name", sha)).thenReturn(new GitHubTree(sha, tree, false));
        provider.calls = 0;
        provider.failOnCall = 2;                                  // batch size 2: the second batch fails

        new RepoIndexer(indexingService, repoRepository, gitHub, chunker, e, store,
                new IndexingProperties("q", 500, 200_000, 2, 0), MODEL).index(10L);

        assertThat(store.rows.get(REPO)).containsExactlyElementsOf(before);
        verify(indexingService).markJobFailedRestoreReady(10L, "IllegalStateException (see server logs for details)");
        verify(indexingService, never()).markDone(org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void theIncrementalIndexerReusesTooAndRecordsTheCounts() {
        ChunkEmbedder e = embedder(1_000_000);
        // indexed: two yml files
        index(e, REPO, MODEL, List.of(chunk("conf/a.yml", "a: 1"), chunk("conf/b.yml", "b: 2")));
        provider.sent.clear();
        Repo repo = indexedRepo();
        String base = repo.getLastIndexedSha();
        String head = "d".repeat(40);
        IndexJob job = IndexJob.incremental(REPO, USER, base);
        ReflectionTestUtils.setField(job, "id", 11L);
        when(gitHub.getBranchHeadSha(USER, "owner/name", "main")).thenReturn(head);
        when(gitHub.compareCommits(USER, "owner/name", base, head)).thenReturn(new GitHubCompare("ahead", 1, 0, 1,
                List.of(new GitHubCompareFile("conf/a.yml", "modified", null, "blob-a"),
                        new GitHubCompareFile("conf/c.yml", "added", null, "blob-c"))));
        // a.yml's content is unchanged at the chunk level (e.g. only whitespace at the end of the file)
        when(gitHub.getBlobText(USER, "owner/name", "blob-a")).thenReturn("a: 1");
        when(gitHub.getBlobText(USER, "owner/name", "blob-c")).thenReturn("c: 3");

        IncrementalIndexer inc = new IncrementalIndexer(indexingService, gitHub, chunker, e, store,
                new IndexingProperties("q", 500, 200_000, 64, 0), MODEL);
        assertThat(inc.run(job, repo)).isTrue();

        assertThat(provider.sent).hasSize(1).allMatch(t -> t.contains("conf/c.yml"));
        verify(indexingService).setEmbeddingStats(org.mockito.ArgumentMatchers.eq(11L),
                org.mockito.ArgumentMatchers.eq(1), org.mockito.ArgumentMatchers.eq(1),
                org.mockito.ArgumentMatchers.longThat(t -> t > 0));
        assertThat(store.rows.get(REPO)).extracting(c -> c.chunk().filePath())
                .containsExactlyInAnyOrder("conf/b.yml", "conf/a.yml", "conf/c.yml");
    }

    @Test
    void aWebhookJobOverBudgetIsFailedOnceWithTheReasonAndTheIndexIsKept() {
        ChunkEmbedder e = embedder(1_000);
        Repo repo = indexedRepo();
        store.replaceRepoIndex(REPO, "sha", MODEL, List.of(), List.of());
        String base = repo.getLastIndexedSha();
        String head = "d".repeat(40);
        IndexJob job = IndexJob.incremental(REPO, USER, base);
        ReflectionTestUtils.setField(job, "id", 12L);
        when(indexingService.markRunning(12L)).thenReturn(Optional.of(job));
        when(repoRepository.findById(REPO)).thenReturn(Optional.of(repo));
        when(gitHub.getBranchHeadSha(USER, "owner/name", "main")).thenReturn(head);
        when(gitHub.compareCommits(USER, "owner/name", base, head)).thenReturn(new GitHubCompare("ahead", 1, 0, 1,
                List.of(new GitHubCompareFile("conf/big.yml", "added", null, "blob-big"))));
        when(gitHub.getBlobText(USER, "owner/name", "blob-big")).thenReturn("x: " + "y".repeat(6_000));
        IncrementalIndexer inc = new IncrementalIndexer(indexingService, gitHub, chunker, e, store,
                new IndexingProperties("q", 500, 200_000, 64, 0), MODEL);

        new RepoIndexer(indexingService, repoRepository, gitHub, chunker, e, store,
                new IndexingProperties("q", 500, 200_000, 64, 0), MODEL, inc).index(12L);

        assertThat(provider.calls).isZero();
        verify(indexingService).markJobFailedKeepRepo(12L,
                IndexBudgetExceededException.CODE + ": " + IndexBudgetExceededException.MESSAGE);
        verify(indexingService, never()).switchToFull(12L);       // no fallback that would try again
        verify(indexingService, never()).markFailed(org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.any());
    }
}
