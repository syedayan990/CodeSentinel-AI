package io.github.syedayan990.codesentinel.indexing;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.github.BinaryBlobException;
import io.github.syedayan990.codesentinel.github.GitHubClient;
import io.github.syedayan990.codesentinel.github.GitHubRateLimitException;
import io.github.syedayan990.codesentinel.github.GitHubRetrier;
import io.github.syedayan990.codesentinel.github.GitHubTree;
import io.github.syedayan990.codesentinel.github.GitHubTreeEntry;
import io.github.syedayan990.codesentinel.indexing.chunking.CodeChunk;
import io.github.syedayan990.codesentinel.indexing.chunking.JavaAstChunker;
import io.github.syedayan990.codesentinel.repos.Repo;
import io.github.syedayan990.codesentinel.repos.RepoRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Fetching inside a whole {@link RepoIndexer} job: retries with a fake clock and sleeper, the fetch concurrency
 * limit, results in the capped order, the token resolved by explicit user id on worker threads, and binary files.
 * GitHub, the embedder and the store are mocks: no network, no database, no OpenAI.
 */
class IndexingFetchTest {

    private static final long JOB = 10L;
    private static final long REPO = 1L;
    private static final long USER = 7L;
    private static final String SHA = "a".repeat(40);
    private static final String MODEL = "text-embedding-3-small";

    private final IndexingService indexingService = mock(IndexingService.class);
    private final RepoRepository repoRepository = mock(RepoRepository.class);
    private final GitHubClient gitHub = mock(GitHubClient.class);
    private final JavaAstChunker chunker = mock(JavaAstChunker.class);
    private final ChunkEmbedder embedder = mock(ChunkEmbedder.class);
    private final ChunkStore chunkStore = mock(ChunkStore.class);

    private final AtomicLong now = new AtomicLong(Instant.parse("2026-12-28T10:00:00Z").toEpochMilli());
    private final List<Duration> sleeps = Collections.synchronizedList(new ArrayList<>());
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(now.get());
        }
    };
    private final GitHubRetrier retrier = new GitHubRetrier(Duration.ofSeconds(60), Duration.ofMinutes(5), 5, clock,
            d -> {
                sleeps.add(d);
                now.addAndGet(d.toMillis());
            }, () -> 0.0);

    @BeforeEach
    void setUp() {
        Repo repo = new Repo(USER, 555L, "owner/name", "main", false);
        ReflectionTestUtils.setField(repo, "id", REPO);
        IndexJob job = new IndexJob(REPO, USER);
        ReflectionTestUtils.setField(job, "id", JOB);
        job.start();
        when(indexingService.markRunning(JOB)).thenReturn(Optional.of(job));
        when(repoRepository.findById(REPO)).thenReturn(Optional.of(repo));
        when(gitHub.getBranchHeadSha(USER, "owner/name", "main")).thenReturn(SHA);
        when(embedder.embedAll(anyList(), any())).thenReturn(List.of());
    }

    private RepoIndexer indexer(int concurrency) {
        IndexingProperties props = new IndexingProperties("q", 500, 200_000, 64, 0, false, concurrency, null);
        return new RepoIndexer(indexingService, repoRepository, gitHub, chunker, embedder, chunkStore, props, MODEL,
                null, retrier);
    }

    private void treeOf(int files) {
        List<GitHubTreeEntry> entries = new ArrayList<>();
        for (int i = 0; i < files; i++) {
            entries.add(new GitHubTreeEntry(String.format("conf/f%02d.yml", i), "blob", "s" + i, 10L));
        }
        when(gitHub.getTree(USER, "owner/name", SHA)).thenReturn(new GitHubTree(SHA, entries, false));
    }

    @SuppressWarnings("unchecked")
    private List<String> embeddedPaths() {
        ArgumentCaptor<List<CodeChunk>> chunks = ArgumentCaptor.forClass(List.class);
        verify(embedder).embedAll(chunks.capture(), any());
        return chunks.getValue().stream().map(CodeChunk::filePath).distinct().toList();
    }

    @Test
    void a429WithRetryAfterOnOneBlobIsRetriedAndTheJobSucceeds() {
        treeOf(3);
        when(gitHub.getBlobText(USER, "owner/name", "s0")).thenReturn("k0: 0");
        when(gitHub.getBlobText(USER, "owner/name", "s1"))
                .thenThrow(new GitHubRateLimitException(Duration.ofSeconds(7), null))
                .thenReturn("k1: 1");
        when(gitHub.getBlobText(USER, "owner/name", "s2")).thenReturn("k2: 2");

        indexer(4).index(JOB);

        verify(indexingService).markDone(eq(JOB), anyInt(), eq(SHA));
        verify(gitHub, times(2)).getBlobText(USER, "owner/name", "s1");
        assertThat(sleeps).isNotEmpty().allMatch(d -> d.equals(Duration.ofSeconds(7)) || d.compareTo(
                Duration.ofSeconds(7)) < 0);
        assertThat(embeddedPaths()).containsExactly("conf/f00.yml", "conf/f01.yml", "conf/f02.yml");
    }

    @Test
    void aPermission403FailsTheJobAtOnceWithItsSafeReasonAndNothingIsReplaced() {
        treeOf(2);
        when(gitHub.getBlobText(USER, "owner/name", "s0")).thenReturn("k0: 0");
        when(gitHub.getBlobText(USER, "owner/name", "s1"))
                .thenThrow(new ApiException(HttpStatus.FORBIDDEN, "GITHUB_FORBIDDEN", "GitHub denied access to this resource."));

        indexer(4).index(JOB);

        verify(gitHub, times(1)).getBlobText(USER, "owner/name", "s1");
        verify(indexingService).markFailed(JOB, "GITHUB_FORBIDDEN: GitHub denied access to this resource.");
        verify(chunkStore, never()).replaceRepoIndex(anyLong(), anyString(), anyString(), anyList(), anyList());
        assertThat(sleeps).isEmpty();
    }

    @Test
    void aRateLimitBeyondTheCapFailsTheJobWithTheSafeTime() {
        treeOf(1);
        when(gitHub.getBlobText(USER, "owner/name", "s0"))
                .thenThrow(new GitHubRateLimitException(Duration.ofHours(1), null));

        indexer(4).index(JOB);

        verify(indexingService).markFailed(JOB,
                "GITHUB_RATE_LIMITED: GitHub rate limit reached, try again after 11:00 UTC.");
        verify(chunkStore, never()).replaceRepoIndex(anyLong(), anyString(), anyString(), anyList(), anyList());
    }

    @Test
    void neverMoreThanTheConfiguredFetchesAreInFlightAndTheOrderIsKept() {
        treeOf(12);
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        Set<String> threads = ConcurrentHashMap.newKeySet();
        Set<Boolean> authenticated = ConcurrentHashMap.newKeySet();
        String caller = Thread.currentThread().getName();
        when(gitHub.getBlobText(eq(USER), eq("owner/name"), anyString())).thenAnswer(inv -> {
            int n = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(n, Math::max);
            threads.add(Thread.currentThread().toString());
            authenticated.add(SecurityContextHolder.getContext().getAuthentication() != null);
            try {
                Thread.sleep(15);
            } finally {
                inFlight.decrementAndGet();
            }
            String sha = inv.getArgument(2);
            return "k" + sha + ": 1";
        });

        indexer(3).index(JOB);

        assertThat(maxInFlight.get()).isBetween(2, 3);           // parallel, but never above the limit
        assertThat(threads).noneMatch(t -> t.contains(caller));   // fetched on worker threads ...
        assertThat(authenticated).containsOnly(false);           // ... with no SecurityContext: user id only
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            expected.add(String.format("conf/f%02d.yml", i));
        }
        assertThat(embeddedPaths()).containsExactlyElementsOf(expected);
        for (int i = 1; i <= 12; i++) {
            verify(indexingService).updateProgress(JOB, i);
        }
        verify(indexingService).markDone(eq(JOB), anyInt(), eq(SHA));
    }

    @Test
    void aBinaryFileIsSkippedCountedAndTheRestIsIndexed() {
        treeOf(3);
        when(gitHub.getBlobText(USER, "owner/name", "s0")).thenReturn("k0: 0");
        when(gitHub.getBlobText(USER, "owner/name", "s1")).thenThrow(new BinaryBlobException());
        when(gitHub.getBlobText(USER, "owner/name", "s2")).thenReturn("k2: 2");

        indexer(4).index(JOB);

        verify(indexingService).setSkippedBinary(JOB, 1);
        assertThat(embeddedPaths()).containsExactly("conf/f00.yml", "conf/f02.yml");
        verify(indexingService).markDone(eq(JOB), anyInt(), eq(SHA));
        verify(indexingService, never()).markFailed(anyLong(), any());
    }
}
