package io.github.syedayan990.codesentinel.indexing;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.mockito.stubbing.Answer;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * IndexingWorker with mocked queue, service and indexer. start() launches a
 * virtual thread; every test stops it in @AfterEach.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class IndexingWorkerTest {

    /** Idle take(): small sleep so the loop doesn't spin; interruptible by stop(). */
    private static final Answer<Optional<Long>> IDLE = inv -> {
        Thread.sleep(20);
        return Optional.empty();
    };

    @Mock
    private IndexingQueue queue;

    @Mock
    private IndexingService indexingService;

    @Mock
    private RepoIndexer indexer;

    private IndexingWorker worker;

    @BeforeEach
    void setUp() {
        worker = new IndexingWorker(queue, indexingService, indexer);
        when(queue.take(any(Duration.class))).thenAnswer(IDLE);
    }

    @AfterEach
    void tearDown() {
        worker.stop();
    }

    @Test
    void startRecoversInOrderDbRunningThenRedisInFlightThenReconcile() {
        List<Long> queued = List.of(3L, 4L);
        when(indexingService.requeueInterruptedJobs()).thenReturn(1);
        when(queue.requeueInFlight()).thenReturn(2);
        when(indexingService.findQueuedJobIds()).thenReturn(queued);
        when(queue.enqueueMissing(queued)).thenReturn(1);

        worker.start();

        InOrder order = inOrder(indexingService, queue);
        order.verify(indexingService).requeueInterruptedJobs();
        order.verify(queue).requeueInFlight();
        order.verify(indexingService).findQueuedJobIds();
        order.verify(queue).enqueueMissing(queued);
        // Worker loop starts consuming only after recovery has finished.
        order.verify(queue, timeout(2000)).take(Duration.ofSeconds(5));
    }

    @Test
    void startWithNothingToRecoverStillReconcilesAndStartsLoop() {
        when(indexingService.findQueuedJobIds()).thenReturn(List.of());

        worker.start();

        verify(queue).enqueueMissing(List.of());
        verify(queue, timeout(2000)).take(any(Duration.class));
    }

    @Test
    void successfulJobIsAcknowledged() {
        when(indexingService.findQueuedJobIds()).thenReturn(List.of());
        when(queue.take(any(Duration.class)))
                .thenReturn(Optional.of(7L))
                .thenAnswer(IDLE);

        worker.start();

        verify(indexer, timeout(2000)).index(7L);
        verify(queue, timeout(2000)).ack(7L);
    }

    @Test
    void unexpectedIndexerExceptionLeavesMessageInProcessing() {
        when(indexingService.findQueuedJobIds()).thenReturn(List.of());
        when(queue.take(any(Duration.class)))
                .thenReturn(Optional.of(8L))
                .thenAnswer(IDLE);
        doThrow(new IllegalStateException("crash")).when(indexer).index(8L);

        worker.start();

        verify(indexer, timeout(2000)).index(8L);
        // Not acked => stays in the :processing list for recovery on next start.
        verify(queue, after(300).never()).ack(anyLong());
    }

    @Test
    void emptyTakeNeverInvokesIndexer() {
        when(indexingService.findQueuedJobIds()).thenReturn(List.of());

        worker.start();

        verify(queue, timeout(2000).atLeast(2)).take(any(Duration.class));
        verify(indexer, never()).index(anyLong());
        verify(queue, never()).ack(anyLong());
    }

    /**
     * Regression: stop() used to return while the worker thread was still inside a
     * Redis call, so that call (and the next loop step) could run after Spring had
     * already stopped the Redis connection factory.
     */
    @Test
    void stopWaitsForTheWorkerToLeaveAnInProgressQueueCall() throws Exception {
        java.util.concurrent.CountDownLatch inTake = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean takeFinished = new java.util.concurrent.atomic.AtomicBoolean();
        when(queue.take(any(Duration.class))).thenAnswer(inv -> {
            inTake.countDown();
            long end = System.nanoTime() + Duration.ofMillis(300).toNanos();
            while (System.nanoTime() < end) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException ignored) {
                    // Like a blocking Redis call that does not react to interrupts.
                }
            }
            takeFinished.set(true);
            return Optional.empty();
        });
        worker.start();
        inTake.await(2, java.util.concurrent.TimeUnit.SECONDS);

        worker.stop();

        org.assertj.core.api.Assertions.assertThat(takeFinished).isTrue();
    }

    @Test
    void lifecycleStopsTheWorkerBeforeRedisAndAllowsARestart() {
        org.assertj.core.api.Assertions.assertThat(worker.getPhase()).isGreaterThan(0);   // Lettuce is phase 0
        org.assertj.core.api.Assertions.assertThat(worker.isAutoStartup()).isFalse();
        org.assertj.core.api.Assertions.assertThat(worker.isRunning()).isFalse();

        worker.start();
        worker.start();                                   // second start is a no-op
        org.assertj.core.api.Assertions.assertThat(worker.isRunning()).isTrue();
        verify(indexingService, timeout(2000).times(1)).requeueInterruptedJobs();

        worker.stop();
        org.assertj.core.api.Assertions.assertThat(worker.isRunning()).isFalse();

        worker.start();                                   // e.g. a paused context being resumed
        org.assertj.core.api.Assertions.assertThat(worker.isRunning()).isTrue();
        verify(queue, timeout(2000).atLeastOnce()).take(any(Duration.class));
    }

    @Test
    void stopBeforeStartIsSafe() {
        // tearDown calls stop() on a worker whose thread was never created.
        verify(indexer, never()).index(anyLong());
    }
}
