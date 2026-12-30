package io.github.syedayan990.codesentinel.webhook;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.indexing.IndexJob;
import io.github.syedayan990.codesentinel.indexing.IndexingService;
import io.github.syedayan990.codesentinel.repos.Repo;
import io.github.syedayan990.codesentinel.repos.RepoRepository;
import io.github.syedayan990.codesentinel.webhook.WebhookDeliveryRepository.Deferred;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Retries of DEFERRED deliveries, with the delivery table, repositories and indexing mocked.
 * {@code sweepOnce()} is called directly; no scheduler timing, database, Redis or network.
 */
@ExtendWith(MockitoExtension.class)
class DeferredWebhookSweeperTest {

    private static final String INDEXED = "a".repeat(40);

    @Mock private WebhookDeliveryRepository deliveries;
    @Mock private RepoRepository repos;
    @Mock private IndexingService indexing;

    private DeferredWebhookSweeper sweeper;

    @BeforeEach
    void setUp() {
        sweeper = new DeferredWebhookSweeper(deliveries, repos, indexing, new WebhookProperties(null, null, null, null));
    }

    private static Repo repo(long id, String indexedSha) {
        Repo r = new Repo(7L, 555L, "owner/name", "main", false);
        ReflectionTestUtils.setField(r, "id", id);
        if (indexedSha != null) {
            r.markReady(indexedSha);
        }
        return r;
    }

    private static IndexJob job(long id, Repo r) {
        IndexJob j = IndexJob.incremental(r.getId(), r.getUserId(), r.getLastIndexedSha());
        ReflectionTestUtils.setField(j, "id", id);
        return j;
    }

    @Test
    void nothingDeferredMeansNothingToDo() {
        when(deliveries.findDeferred(DeferredWebhookSweeper.BATCH)).thenReturn(List.of());

        assertThat(sweeper.sweepOnce()).isZero();

        verify(deliveries, never()).resolveDeferred(any(), anyList(), anyList());
        verifyNoInteractions(repos, indexing);
    }

    @Test
    void aRepositoryWhoseJobFinishedGetsItsIncrementalJobNow() {
        Repo r1 = repo(1, INDEXED);
        when(deliveries.findDeferred(DeferredWebhookSweeper.BATCH)).thenReturn(List.of(new Deferred("d-1", List.of(1L))));
        when(repos.findById(1L)).thenReturn(Optional.of(r1));
        when(indexing.startIncremental(r1)).thenReturn(Optional.of(job(30, r1)));

        assertThat(sweeper.sweepOnce()).isEqualTo(1);

        verify(deliveries).resolveDeferred("d-1", List.of(), List.of(30L));
    }

    @Test
    void aRepositoryThatIsStillBusyStaysPending() {
        Repo r1 = repo(1, INDEXED);
        when(deliveries.findDeferred(DeferredWebhookSweeper.BATCH)).thenReturn(List.of(new Deferred("d-1", List.of(1L))));
        when(repos.findById(1L)).thenReturn(Optional.of(r1));
        when(indexing.startIncremental(r1)).thenReturn(Optional.empty());

        assertThat(sweeper.sweepOnce()).isZero();

        verify(deliveries).resolveDeferred("d-1", List.of(1L), List.of());
    }

    @Test
    void deletedOrNeverIndexedRepositoriesAreDropped() {
        when(deliveries.findDeferred(DeferredWebhookSweeper.BATCH))
                .thenReturn(List.of(new Deferred("d-1", List.of(1L, 2L))));
        when(repos.findById(1L)).thenReturn(Optional.empty());
        when(repos.findById(2L)).thenReturn(Optional.of(repo(2, null)));

        assertThat(sweeper.sweepOnce()).isZero();

        verify(deliveries).resolveDeferred("d-1", List.of(), List.of());
        verifyNoInteractions(indexing);
    }

    @Test
    void aFailureForOneRepositoryKeepsItPendingAndTheOthersContinue() {
        Repo failing = repo(1, INDEXED);
        Repo ok = repo(2, INDEXED);
        when(deliveries.findDeferred(DeferredWebhookSweeper.BATCH))
                .thenReturn(List.of(new Deferred("d-1", List.of(1L, 2L))));
        when(repos.findById(1L)).thenReturn(Optional.of(failing));
        when(repos.findById(2L)).thenReturn(Optional.of(ok));
        when(indexing.startIncremental(failing))
                .thenThrow(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "QUEUE_UNAVAILABLE", "down"));
        when(indexing.startIncremental(ok)).thenReturn(Optional.of(job(31, ok)));

        assertThat(sweeper.sweepOnce()).isEqualTo(1);

        verify(deliveries).resolveDeferred("d-1", List.of(1L), List.of(31L));
    }

    @Test
    void aRepositoryLookupFailureAlsoKeepsItPending() {
        when(deliveries.findDeferred(DeferredWebhookSweeper.BATCH)).thenReturn(List.of(new Deferred("d-1", List.of(1L))));
        when(repos.findById(1L)).thenThrow(new IllegalStateException("db"));

        assertThat(sweeper.sweepOnce()).isZero();

        verify(deliveries).resolveDeferred("d-1", List.of(1L), List.of());
    }

    @Test
    void aDeliveryThatCannotBeResolvedIsSkippedAndNotCountedButOthersProceed() {
        Repo r1 = repo(1, INDEXED);
        Repo r2 = repo(2, INDEXED);
        when(deliveries.findDeferred(DeferredWebhookSweeper.BATCH)).thenReturn(List.of(
                new Deferred("d-1", List.of(1L)), new Deferred("d-2", List.of(2L))));
        when(repos.findById(1L)).thenReturn(Optional.of(r1));
        when(repos.findById(2L)).thenReturn(Optional.of(r2));
        when(indexing.startIncremental(r1)).thenReturn(Optional.of(job(40, r1)));
        when(indexing.startIncremental(r2)).thenReturn(Optional.of(job(41, r2)));
        doThrow(new IllegalStateException("db")).when(deliveries).resolveDeferred("d-1", List.of(), List.of(40L));

        assertThat(sweeper.sweepOnce()).isEqualTo(1);

        verify(deliveries).resolveDeferred("d-2", List.of(), List.of(41L));
    }

    @Test
    void startAndStopAreIdempotentAndStopRunsBeforeLowerPhases() {
        DeferredWebhookSweeper s = new DeferredWebhookSweeper(deliveries, repos, indexing,
                new WebhookProperties(null, null, Duration.ofHours(1), null));

        assertThat(s.isRunning()).isFalse();
        s.start();
        s.start();
        assertThat(s.isRunning()).isTrue();
        s.stop();
        s.stop();
        assertThat(s.isRunning()).isFalse();
        assertThat(s.getPhase()).isEqualTo(Integer.MAX_VALUE - 100);
        // The first tick is an hour away, so nothing ran.
        verifyNoInteractions(deliveries, repos, indexing);
    }
}
