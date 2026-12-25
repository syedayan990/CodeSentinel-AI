package in.CodeSentinel.CodeSentinel_AI.agent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Step 8: bounded execution, claiming, lease renewal, recovery and shutdown with a mocked repository (no database). */
class AgentWorkerTest {

    private static final String W = "unit-worker";
    private final AgentRunRepository runs = mock(AgentRunRepository.class);
    private final AgentReviewer reviewer = mock(AgentReviewer.class);
    private AgentWorker worker;

    private static AgentWorkerProperties props(int threads, int queue, Duration lease, Duration renew) {
        return new AgentWorkerProperties(threads, queue, lease, renew, Duration.ofHours(1), Duration.ofMinutes(5),
                Duration.ofMinutes(30), Duration.ofSeconds(2));
    }

    private AgentWorker start(AgentWorkerProperties p) {
        worker = new AgentWorker(runs, reviewer, p, W);
        worker.start();
        return worker;
    }

    @AfterEach
    void stop() {
        if (worker != null) {
            worker.stop();
        }
    }

    private static AgentRunRepository.RunRow row(UUID id) {
        return new AgentRunRepository.RunRow(id, 7L, 2L, "Review PR #3", 3, AgentRunStatus.RUNNING, 8, 0, null, null,
                null, null, Instant.now(), Instant.now(), null);
    }

    private void claimable(UUID id) {
        when(runs.claimQueued(eq(id), eq(W), any(), any())).thenReturn(true);
        when(runs.findRunForWorker(id, W)).thenReturn(Optional.of(row(id)));
        when(runs.finishOwned(eq(id), eq(W), any(), any(), any(), any())).thenReturn(true);
    }

    // ------------------------------------------------------------------ properties

    @Test
    void workerPropertiesHaveSafeDefaultsAndRejectUnsafeValues() {
        AgentWorkerProperties d = AgentWorkerProperties.defaults();
        assertThat(d.threads()).isEqualTo(2);
        assertThat(d.queueCapacity()).isEqualTo(8);
        assertThat(d.renewInterval().multipliedBy(3)).isLessThanOrEqualTo(d.leaseDuration());
        assertThatThrownBy(() -> props(0, 1, Duration.ofMinutes(1), Duration.ofSeconds(10)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> props(1, 1, Duration.ofSeconds(60), Duration.ofSeconds(30)))   // renew > lease/3
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AgentWorkerProperties(1, 1, Duration.ofMinutes(1), Duration.ofSeconds(10),
                Duration.ofMinutes(1), Duration.ofMinutes(30), Duration.ofMinutes(5), Duration.ZERO))   // timeout <= orphan
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(AgentWorker.defaultWorkerId()).hasSizeLessThanOrEqualTo(100).isNotBlank();
        assertThat(AgentWorker.defaultWorkerId()).isNotEqualTo(AgentWorker.defaultWorkerId());   // unique per instance
    }

    // ------------------------------------------------------------------ execution

    @Test
    void claimedRunIsReviewedAndFinishedByItsOwner() {
        UUID id = UUID.randomUUID();
        claimable(id);
        AgentReviewer.Outcome outcome = new AgentReviewer.Outcome(AgentRunStatus.COMPLETED, 42, null, null, false);
        when(reviewer.review(any(), eq(W), any())).thenReturn(outcome);
        start(props(1, 1, Duration.ofMinutes(3), Duration.ofSeconds(30))).submit(id);
        verify(runs, timeout(5_000)).finishOwned(id, W, AgentRunStatus.COMPLETED, 42, null, null);
    }

    @Test
    void aRunClaimedByAnotherWorkerIsNotReviewed() {
        UUID id = UUID.randomUUID();
        when(runs.claimQueued(eq(id), eq(W), any(), any())).thenReturn(false);
        start(props(1, 1, Duration.ofMinutes(3), Duration.ofSeconds(30))).submit(id);
        verify(runs, timeout(5_000)).claimQueued(eq(id), eq(W), any(), any());
        verify(reviewer, after(300).never()).review(any(), anyString(), any());
        verify(runs, never()).finishOwned(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    void concurrencyIsBoundedAndAFullQueueRejectsWithoutClaiming() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger concurrent = new AtomicInteger();
        AtomicInteger maxConcurrent = new AtomicInteger();
        when(runs.claimQueued(any(), eq(W), any(), any())).thenReturn(true);
        when(runs.findRunForWorker(any(), eq(W))).thenAnswer(i -> Optional.of(row(i.getArgument(0))));
        when(runs.finishOwned(any(), eq(W), any(), any(), any(), any())).thenReturn(true);
        when(reviewer.review(any(), eq(W), any())).thenAnswer(inv -> {
            maxConcurrent.accumulateAndGet(concurrent.incrementAndGet(), Math::max);
            release.await(10, TimeUnit.SECONDS);
            concurrent.decrementAndGet();
            return new AgentReviewer.Outcome(AgentRunStatus.COMPLETED, 1, null, null, false);
        });
        AgentWorker w = start(props(2, 1, Duration.ofMinutes(3), Duration.ofSeconds(30)));
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        UUID c = UUID.randomUUID();
        UUID d = UUID.randomUUID();
        w.submit(a);
        w.submit(b);
        verify(reviewer, timeout(5_000).times(2)).review(any(), eq(W), any());   // both threads busy
        w.submit(c);                                                            // fills the queue (capacity 1)
        assertThatThrownBy(() -> w.submit(d)).isInstanceOf(RejectedExecutionException.class);
        verify(runs, never()).claimQueued(eq(d), anyString(), any(), any());   // rejection never claims
        release.countDown();
        verify(runs, timeout(5_000)).finishOwned(eq(c), eq(W), any(), any(), any(), any());
        assertThat(maxConcurrent.get()).isEqualTo(2);
    }

    @Test
    void leaseIsRenewedIndependentlyWhileTheReviewIsBlocked() throws Exception {
        UUID id = UUID.randomUUID();
        claimable(id);
        when(runs.renewLease(eq(id), eq(W), any())).thenReturn(true);
        CountDownLatch release = new CountDownLatch(1);
        when(reviewer.review(any(), eq(W), any())).thenAnswer(inv -> {
            release.await(10, TimeUnit.SECONDS);   // e.g. a slow model request
            return new AgentReviewer.Outcome(AgentRunStatus.COMPLETED, 1, null, null, false);
        });
        start(props(1, 1, Duration.ofMillis(900), Duration.ofMillis(100))).submit(id);
        verify(runs, timeout(5_000).atLeast(3)).renewLease(eq(id), eq(W), eq(Duration.ofMillis(900)));
        release.countDown();
        verify(runs, timeout(5_000)).finishOwned(eq(id), eq(W), any(), any(), any(), any());
    }

    @Test
    void lostLeaseStopsTheReviewAndNothingIsWritten() throws Exception {
        UUID id = UUID.randomUUID();
        claimable(id);
        when(runs.renewLease(eq(id), eq(W), any())).thenReturn(false);   // another worker recovered it
        AtomicReference<AgentReviewer.RunControl> control = new AtomicReference<>();
        when(reviewer.review(any(), eq(W), any())).thenAnswer(inv -> {
            AgentReviewer.RunControl c = inv.getArgument(2);
            control.set(c);
            long deadline = System.currentTimeMillis() + 5_000;
            while (!c.ownershipLost() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            return AgentReviewer.Outcome.lost(5);
        });
        start(props(1, 1, Duration.ofMillis(900), Duration.ofMillis(100))).submit(id);
        verify(runs, timeout(5_000)).renewLease(eq(id), eq(W), any());
        verify(reviewer, timeout(5_000)).review(any(), eq(W), any());
        long deadline = System.currentTimeMillis() + 5_000;
        while (!(control.get() != null && control.get().ownershipLost()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertThat(control.get().ownershipLost()).isTrue();
        verify(runs, after(500).never()).finishOwned(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    void databaseOutageCountsAsLostOnlyAfterTheLeaseMustHaveExpired() {
        AgentWorker w = new AgentWorker(runs, reviewer, props(1, 1, Duration.ofMillis(300), Duration.ofMillis(100)), W);
        UUID id = UUID.randomUUID();
        when(runs.renewLease(eq(id), eq(W), any())).thenThrow(new RuntimeException("connection refused"));
        AgentWorker.RunHandle h = new AgentWorker.RunHandle();
        w.renew(id, h);
        assertThat(h.ownershipLost()).isFalse();            // a single failed renewal is not a lost lease
        h.lastRenewedNanos = System.nanoTime() - Duration.ofMillis(400).toNanos();
        w.renew(id, h);
        assertThat(h.ownershipLost()).isTrue();             // the lease has certainly run out by now
    }

    // ------------------------------------------------------------------ recovery and shutdown

    @Test
    void recoveryFinalizesExpiredLeasesExpiresOldQueuedRunsAndOffersOrphans() {
        UUID orphan = UUID.randomUUID();
        when(runs.recoverExpired(eq(W), anyInt())).thenReturn(List.of(UUID.randomUUID()));
        when(runs.findQueuedOlderThan(eq(Duration.ofMinutes(5)), anyInt())).thenReturn(List.of(orphan));
        when(runs.claimQueued(eq(orphan), eq(W), any(), any())).thenReturn(false);   // another instance got it
        AgentWorker w = start(props(1, 1, Duration.ofMinutes(3), Duration.ofSeconds(30)));
        w.recover();
        verify(runs).recoverExpired(W, AgentWorker.RECOVERY_BATCH);
        verify(runs).expireQueued(Duration.ofMinutes(30));
        verify(runs, timeout(5_000)).claimQueued(eq(orphan), eq(W), any(), any());   // offered via the atomic claim
        verify(reviewer, never()).review(any(), anyString(), any());
    }

    @Test
    void thereIsNoStartupMassFailure() {
        start(props(1, 1, Duration.ofMinutes(3), Duration.ofSeconds(30)));
        verify(runs, after(300).never()).recoverExpired(anyString(), anyInt());   // first pass waits a full interval
        verify(runs, never()).expireQueued(any());
    }

    @Test
    void shutdownStopsRunningReviewsAsAgentShutdownAndRefusesNewWork() throws Exception {
        UUID id = UUID.randomUUID();
        claimable(id);
        when(reviewer.review(any(), eq(W), any())).thenAnswer(inv -> {
            AgentReviewer.RunControl c = inv.getArgument(2);
            long deadline = System.currentTimeMillis() + 5_000;
            while (!c.stopRequested() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            return AgentReviewer.Outcome.failed(AgentErrorCode.AGENT_SHUTDOWN, 7);
        });
        AgentWorker w = start(props(1, 1, Duration.ofMinutes(3), Duration.ofSeconds(30)));
        w.submit(id);
        verify(reviewer, timeout(5_000)).review(any(), eq(W), any());
        w.stop();
        verify(runs).finishOwned(id, W, AgentRunStatus.FAILED, 7, null, AgentErrorCode.AGENT_SHUTDOWN);
        assertThat(w.isRunning()).isFalse();
        assertThatThrownBy(() -> w.submit(UUID.randomUUID())).isInstanceOf(RejectedExecutionException.class);
        worker = null;
    }
}
