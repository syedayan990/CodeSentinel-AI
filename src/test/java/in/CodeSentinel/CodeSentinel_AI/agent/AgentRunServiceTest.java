package in.CodeSentinel.CodeSentinel_AI.agent;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Step 7: request validation, ownership, READY check, queueing and AGENT_BUSY (mocked repository and worker). */
class AgentRunServiceTest {

    private static final UUID RUN = UUID.fromString("00000000-0000-0000-0000-0000000000d1");
    private AgentRunRepository runs;
    private AgentWorker worker;
    private AgentRunService service;

    @BeforeEach
    void setUp() {
        runs = mock(AgentRunRepository.class);
        worker = mock(AgentWorker.class);
        service = new AgentRunService(runs, AgentProperties.defaults(), worker);
        when(runs.findOwnedRepo(7L, 2L)).thenReturn(Optional.of(new AgentRunRepository.RepoRef(2L, "o/r", "READY", "b".repeat(40))));
        when(runs.insertQueued(anyLong(), anyLong(), anyString(), anyInt(), anyInt())).thenReturn(RUN);
        when(runs.findRun(RUN, 7L)).thenReturn(Optional.of(new AgentRunRepository.RunRow(RUN, 7L, 2L, "Review PR #3", 3,
                AgentRunStatus.QUEUED, 8, 0, null, null, null, null, Instant.now(), null, null)));
    }

    private static void assertApiError(Runnable r, HttpStatus status, String code) {
        assertThatThrownBy(r::run).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(status);
            assertThat(e.getCode()).isEqualTo(code);
        });
    }

    @Test
    void ownedReadyRepositoryIsQueuedBeforeItIsSubmitted() {
        AgentRunRepository.RunRow run = service.start(7L, 2L, "  Review PR #3  ", null, null);
        assertThat(run.status()).isEqualTo(AgentRunStatus.QUEUED);
        var order = inOrder(runs, worker);
        order.verify(runs).findOwnedRepo(7L, 2L);
        order.verify(runs).insertQueued(7L, 2L, "Review PR #3", 3, 8);   // default steps, trimmed goal
        order.verify(worker).submit(RUN);
    }

    @Test
    void unownedRepositoryIs404AndNothingIsCreated() {
        assertApiError(() -> service.start(8L, 2L, "Review PR #3", null, null), HttpStatus.NOT_FOUND, "REPO_NOT_FOUND");
        verify(runs, never()).insertQueued(anyLong(), anyLong(), anyString(), anyInt(), anyInt());
        verifyNoInteractions(worker);
    }

    @Test
    void repositoryThatIsNotReadyIs409() {
        for (String status : List.of("CONNECTED", "INDEXING", "FAILED")) {
            when(runs.findOwnedRepo(7L, 5L)).thenReturn(Optional.of(new AgentRunRepository.RepoRef(5L, "o/r", status, null)));
            assertApiError(() -> service.start(7L, 5L, "Review PR #3", null, null), HttpStatus.CONFLICT, "REPO_NOT_READY");
        }
        verify(runs, never()).insertQueued(anyLong(), anyLong(), anyString(), anyInt(), anyInt());
    }

    @Test
    void prNumberMustBeValidAndUnambiguous() {
        assertApiError(() -> service.start(7L, 2L, "Review the auth change", null, null), HttpStatus.BAD_REQUEST, "PR_NUMBER_REQUIRED");
        assertApiError(() -> service.start(7L, 2L, "Review PR 3 and PR 4", null, null), HttpStatus.BAD_REQUEST, "PR_NUMBER_REQUIRED");
        assertApiError(() -> service.start(7L, 2L, "Review PR #3", 4, null), HttpStatus.BAD_REQUEST, "PR_NUMBER_MISMATCH");
        assertApiError(() -> service.start(7L, 2L, "Review it", 0, null), HttpStatus.BAD_REQUEST, "INVALID_PR_NUMBER");
        assertApiError(() -> service.start(7L, 2L, "Review it", -1, null), HttpStatus.BAD_REQUEST, "INVALID_PR_NUMBER");
        service.start(7L, 2L, "Review the auth change", 9, null);
        verify(runs).insertQueued(7L, 2L, "Review the auth change", 9, 8);
    }

    @Test
    void maxStepsIsBoundedByTheConfiguredHardLimit() {
        assertApiError(() -> service.start(7L, 2L, "Review PR #3", null, 0), HttpStatus.BAD_REQUEST, "INVALID_MAX_STEPS");
        assertApiError(() -> service.start(7L, 2L, "Review PR #3", null, 16), HttpStatus.BAD_REQUEST, "INVALID_MAX_STEPS");
        assertApiError(() -> service.start(7L, 2L, "Review PR #3", null, 50), HttpStatus.BAD_REQUEST, "INVALID_MAX_STEPS");
        AgentRunService lower = new AgentRunService(runs,
                new AgentProperties(4, 10, null, null, null, null, null, null, null, null, null), worker);
        assertApiError(() -> lower.start(7L, 2L, "Review PR #3", null, 11), HttpStatus.BAD_REQUEST, "INVALID_MAX_STEPS");
        lower.start(7L, 2L, "Review PR #3", null, 10);
        verify(runs).insertQueued(7L, 2L, "Review PR #3", 3, 10);
    }

    @Test
    void goalIsValidated() {
        assertApiError(() -> service.start(7L, 2L, "   ", 3, null), HttpStatus.BAD_REQUEST, "INVALID_GOAL");
        assertApiError(() -> service.start(7L, 2L, null, 3, null), HttpStatus.BAD_REQUEST, "INVALID_GOAL");
        assertApiError(() -> service.start(7L, 2L, "g".repeat(501), 3, null), HttpStatus.BAD_REQUEST, "INVALID_GOAL");
        assertApiError(() -> service.start(0L, 2L, "Review PR #3", null, null), HttpStatus.UNAUTHORIZED, "INVALID_TOKEN");
        verifyNoInteractions(worker);
    }

    @Test
    void executorRejectionPersistsAgentBusyAndReturns503() {
        doThrow(new RejectedExecutionException("full")).when(worker).submit(RUN);
        assertApiError(() -> service.start(7L, 2L, "Review PR #3", null, null), HttpStatus.SERVICE_UNAVAILABLE, "AGENT_BUSY");
        verify(runs).failQueued(RUN, 7L, AgentErrorCode.AGENT_BUSY);
    }

    @Test
    void readsAreScopedToTheCaller() {
        when(runs.findSteps(RUN, 7L)).thenReturn(List.of());
        assertThat(service.get(7L, RUN)).isPresent();
        assertThat(service.get(8L, RUN)).isEmpty();
        assertThat(service.get(7L, null)).isEmpty();
        verify(runs, never()).findSteps(RUN, 8L);   // steps are read only after ownership is confirmed
    }

    @Test
    void serviceNeverAcceptsAUserIdFromRequestData() {
        // Part 10 added a start(..., maxTokens) overload: EVERY start variant takes the authenticated id first
        assertThat(AgentRunService.class.getDeclaredMethods()).filteredOn(m -> m.getName().equals("start"))
                .hasSize(2)
                .allSatisfy(m -> assertThat(m.getParameterTypes()[0]).isEqualTo(long.class));
        verify(worker, never()).submit(any());
    }
}
