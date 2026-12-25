package in.CodeSentinel.CodeSentinel_AI.action;

import in.CodeSentinel.CodeSentinel_AI.agent.AgentRunRepository;
import in.CodeSentinel.CodeSentinel_AI.agent.AgentRunStatus;
import in.CodeSentinel.CodeSentinel_AI.agent.AgentWorker;
import in.CodeSentinel.CodeSentinel_AI.agent.review.ReviewReport;
import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Step 11 preflight B4: only a COMPLETED review can be an action source (offline). */
class ActionRunServiceTest {

    private static final long USER = 7L;
    private static final UUID SOURCE = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
    private static final UUID ACTION = UUID.fromString("00000000-0000-0000-0000-0000000000b2");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private AgentRunRepository runs;
    private AgentWorker worker;
    private ActionRunService service;

    @BeforeEach
    void setUp() {
        runs = mock(AgentRunRepository.class);
        worker = mock(AgentWorker.class);
        service = new ActionRunService(runs, worker, ActionProperties.defaults(), JSON);
        when(runs.findSourceRunId(SOURCE)).thenReturn(Optional.empty());   // the source is a review run
    }

    private static String reportWithOneFinding() {
        return JSON.writeValueAsString(new ReviewReport("summary", List.of(new ReviewReport.ValidatedFinding(
                "src/main/java/org/springframework/samples/petclinic/owner/PetValidator.java", 12,
                ReviewReport.Scope.LINE, ReviewReport.Severity.HIGH, "t", "e", null)),
                new ReviewReport.Validation(1, 1, Map.of(), false)));
    }

    private static AgentRunRepository.RunRow run(UUID id, AgentRunStatus status, String resultJson) {
        return new AgentRunRepository.RunRow(id, USER, 2L, "Review PR #3", 3, status, 8, 3, 1000, "m", resultJson,
                null, Instant.now(), Instant.now(), Instant.now());
    }

    @Test
    void aCompletedReviewWithFindingsStartsAnActionRun() {
        when(runs.findRun(SOURCE, USER)).thenReturn(Optional.of(run(SOURCE, AgentRunStatus.COMPLETED, reportWithOneFinding())));
        when(runs.insertQueuedAction(USER, 2L, "Open an issue", 3, 2, SOURCE)).thenReturn(ACTION);
        AgentRunRepository.RunRow queued = run(ACTION, AgentRunStatus.QUEUED, null);
        when(runs.findRun(ACTION, USER)).thenReturn(Optional.of(queued));

        assertThat(service.start(USER, SOURCE, "  Open an issue  ")).isSameAs(queued);

        verify(runs).insertQueuedAction(USER, 2L, "Open an issue", 3, 2, SOURCE);
        verify(worker).submit(ACTION);
    }

    /**
     * Part 10 (Stage 2 audit, issue 1): the token budget is inherited atomically INSIDE the repository's action-run
     * insert (copied from the source row in the same statement; proven against PostgreSQL in
     * RunTokenAccountingPostgresIT). The service must therefore create action runs only through that insert, for
     * the authenticated owner and the validated source, and never read or pass a budget itself.
     */
    @Test
    void anActionRunIsCreatedOnlyThroughTheBudgetInheritingInsert() {
        when(runs.findRun(SOURCE, USER)).thenReturn(Optional.of(run(SOURCE, AgentRunStatus.COMPLETED, reportWithOneFinding())));
        when(runs.insertQueuedAction(USER, 2L, "Open an issue", 3, 2, SOURCE)).thenReturn(ACTION);
        when(runs.findRun(ACTION, USER)).thenReturn(Optional.of(run(ACTION, AgentRunStatus.QUEUED, null)));

        service.start(USER, SOURCE, "Open an issue");

        verify(runs).insertQueuedAction(USER, 2L, "Open an issue", 3, 2, SOURCE);
        verify(runs, never()).insertQueued(anyLong(), anyLong(), anyString(), anyInt(), anyInt());
        verify(runs, never()).insertQueued(anyLong(), anyLong(), anyString(), anyInt(), anyInt(), any());
        verify(runs, never()).findTokenBudget(any());
    }

    @ParameterizedTest
    @EnumSource(value = AgentRunStatus.class, names = {"INCOMPLETE", "STEP_LIMIT_REACHED"})
    void incompleteAndStepLimitedReviewsAreRefusedBeforeAnyInsert(AgentRunStatus status) {
        // even with validated findings: V7 requires the source to be COMPLETED
        when(runs.findRun(SOURCE, USER)).thenReturn(Optional.of(run(SOURCE, status, reportWithOneFinding())));

        assertThatThrownBy(() -> service.start(USER, SOURCE, "Open an issue"))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.getCode()).isEqualTo("SOURCE_REVIEW_NOT_COMPLETED");
                    assertThat(e.getMessage()).contains("COMPLETED", status.name());
                });
        verify(runs, never()).insertQueuedAction(anyLong(), anyLong(), anyString(), anyInt(), anyInt(), any());
        verify(worker, never()).submit(any());
    }

    @ParameterizedTest
    @EnumSource(value = AgentRunStatus.class, mode = EnumSource.Mode.EXCLUDE, names = {"COMPLETED"})
    void everyOtherStatusIsRefusedWithTheSameStableCode(AgentRunStatus status) {
        when(runs.findRun(SOURCE, USER)).thenReturn(Optional.of(run(SOURCE, status, reportWithOneFinding())));

        assertThatThrownBy(() -> service.start(USER, SOURCE, "Open an issue"))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.getCode()).isEqualTo(ActionRunService.SOURCE_REVIEW_NOT_COMPLETED);
                });
        verify(runs, never()).insertQueuedAction(anyLong(), anyLong(), anyString(), anyInt(), anyInt(), any());
    }

    @Test
    void theOtherSourceChecksAreUnchanged() {
        // an ACTION run is not a valid source
        when(runs.findRun(SOURCE, USER)).thenReturn(Optional.of(run(SOURCE, AgentRunStatus.COMPLETED, reportWithOneFinding())));
        when(runs.findSourceRunId(SOURCE)).thenReturn(Optional.of(UUID.randomUUID()));
        assertThatThrownBy(() -> service.start(USER, SOURCE, "g"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("SOURCE_NOT_A_REVIEW"));

        // a COMPLETED review without findings
        when(runs.findSourceRunId(SOURCE)).thenReturn(Optional.empty());
        when(runs.findRun(SOURCE, USER)).thenReturn(Optional.of(run(SOURCE, AgentRunStatus.COMPLETED, null)));
        assertThatThrownBy(() -> service.start(USER, SOURCE, "g"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo("SOURCE_HAS_NO_FINDINGS"));

        // unknown or someone else's run
        when(runs.findRun(SOURCE, USER)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.start(USER, SOURCE, "g"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));

        verify(runs, never()).insertQueuedAction(anyLong(), anyLong(), anyString(), anyInt(), anyInt(), any());
    }
}
