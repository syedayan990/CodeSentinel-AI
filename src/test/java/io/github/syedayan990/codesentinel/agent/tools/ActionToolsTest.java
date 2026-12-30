package io.github.syedayan990.codesentinel.agent.tools;

import io.github.syedayan990.codesentinel.action.ActionDraft;
import io.github.syedayan990.codesentinel.action.ActionType;
import io.github.syedayan990.codesentinel.agent.AgentErrorCode;
import io.github.syedayan990.codesentinel.agent.AgentRunRepository;
import io.github.syedayan990.codesentinel.agent.AgentStepStatus;
import io.github.syedayan990.codesentinel.agent.StepBudget;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The two write-proposal tools (offline; a recording fake repository, no Mockito). */
class ActionToolsTest {

    private static final UUID RUN = UUID.fromString("00000000-0000-0000-0000-000000000042");
    private static final String W = "host:1:abcd1234";
    private static final int PR = 3;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Records step calls instead of writing them; never touches a database. */
    static final class RecordingRuns extends AgentRunRepository {
        record Started(UUID runId, long userId, String workerId, int stepNo, String tool, Map<String, Object> input) {
        }

        record Completed(long stepId, AgentStepStatus status, Integer outputChars, AgentErrorCode code) {
        }

        final List<Started> started = new ArrayList<>();
        final List<Completed> completed = new ArrayList<>();
        boolean failStart;
        boolean failComplete;

        RecordingRuns() {
            super(null, null, null);
        }

        @Override
        public long startStep(UUID runId, long userId, String workerId, int stepNo, String tool,
                              Map<String, Object> input) {
            if (failStart) {
                throw new IllegalStateException("db down");
            }
            started.add(new Started(runId, userId, workerId, stepNo, tool, Map.copyOf(input)));
            return 100 + started.size();
        }

        @Override
        public void completeStep(long stepId, UUID runId, String workerId, AgentStepStatus status,
                                 Integer outputChars, AgentErrorCode errorCode, long durationMs) {
            if (failComplete) {
                throw new IllegalStateException("db down");
            }
            assertThat(runId).isEqualTo(RUN);
            assertThat(workerId).isEqualTo(W);
            assertThat(durationMs).isNotNegative();
            completed.add(new Completed(stepId, status, outputChars, errorCode));
        }
    }

    private final RecordingRuns runs = new RecordingRuns();

    private ActionTools tools(int steps) {
        return new ActionTools(new ActionTools.Context(7L, RUN, W, "o/r", PR), new StepBudget(steps), runs, JSON,
                200, 6_000);
    }

    private static String errorOf(String out) {
        assertThat(out).contains("\"status\":\"ERROR\"");
        return JSON.readTree(out).get("error").asString();
    }

    @Test
    void createIssueRecordsADraftAndOnlyLengthsInTheStep() {
        ActionTools t = tools(2);
        String title = "  NPE in OrderService  ";
        String body = "OrderService.java line 12 dereferences `order` before the null check.";

        String out = t.createIssue(title, body);

        assertThat(out).contains("\"status\":\"PROPOSED\"", "nothing was posted");
        ActionDraft d = t.draft().orElseThrow();
        assertThat(d.type()).isEqualTo(ActionType.CREATE_ISSUE);
        assertThat(d.title()).isEqualTo("NPE in OrderService");
        assertThat(d.prNumber()).isNull();
        assertThat(d.body()).isEqualTo(body + ActionDraft.FOOTER + ActionDraft.marker(d.approvalId()));

        assertThat(runs.started).containsExactly(new RecordingRuns.Started(RUN, 7L, W, 1, ActionTools.CREATE_ISSUE,
                Map.of("actionType", "CREATE_ISSUE", "titleLength", title.length(), "bodyLength", body.length())));
        // the step stores metadata only: never the title or body text
        String recorded = runs.started.get(0).input().toString();
        assertThat(recorded).doesNotContain("NPE", "OrderService", "dereferences");
        assertThat(out).doesNotContain("NPE", "dereferences");
        assertThat(runs.completed).containsExactly(
                new RecordingRuns.Completed(101, AgentStepStatus.OK, out.length(), null));

        // a PR comment records the run's PR number, and nothing else from the model
        RecordingRuns other = new RecordingRuns();
        ActionTools c = new ActionTools(new ActionTools.Context(7L, RUN, W, "o/r", PR), new StepBudget(1), other, JSON,
                200, 6_000);
        assertThat(c.commentOnPr(PR, "Please add a test.")).contains("PROPOSED");
        assertThat(c.draft().orElseThrow().prNumber()).isEqualTo(PR);
        assertThat(c.draft().orElseThrow().title()).isNull();
        assertThat(other.started.get(0).input())
                .isEqualTo(Map.of("actionType", "COMMENT_ON_PR", "prNumber", PR, "bodyLength", 18));
    }

    @Test
    void invalidProposalsAreRejectedWithCodes() {
        String ghToken = "ghp_" + "a1B2c3D4e5".repeat(4);
        Object[][] cases = {
                {AgentErrorCode.INVALID_TITLE, (java.util.function.Function<ActionTools, String>) t -> t.createIssue("   ", "b")},
                {AgentErrorCode.INVALID_TITLE, (java.util.function.Function<ActionTools, String>) t -> t.createIssue(null, "b")},
                {AgentErrorCode.INVALID_TITLE, (java.util.function.Function<ActionTools, String>) t -> t.createIssue("two\nlines", "b")},
                {AgentErrorCode.INVALID_TITLE, (java.util.function.Function<ActionTools, String>) t -> t.createIssue("x".repeat(201), "b")},
                {AgentErrorCode.INVALID_BODY, (java.util.function.Function<ActionTools, String>) t -> t.createIssue("T", "  ")},
                {AgentErrorCode.INVALID_BODY, (java.util.function.Function<ActionTools, String>) t -> t.createIssue("T", "x".repeat(6_001))},
                {AgentErrorCode.INVALID_BODY, (java.util.function.Function<ActionTools, String>) t -> t.commentOnPr(PR, null)},
                {AgentErrorCode.WRONG_PR, (java.util.function.Function<ActionTools, String>) t -> t.commentOnPr(PR + 1, "b")},
                {AgentErrorCode.SECRET_IN_CONTENT, (java.util.function.Function<ActionTools, String>) t -> t.createIssue("T", "token " + ghToken)},
                {AgentErrorCode.SECRET_IN_CONTENT, (java.util.function.Function<ActionTools, String>) t -> t.createIssue("leak " + ghToken, "b")},
                {AgentErrorCode.SECRET_IN_CONTENT, (java.util.function.Function<ActionTools, String>) t -> t.commentOnPr(PR, "-----BEGIN RSA PRIVATE KEY-----")},
        };
        ActionTools t = tools(15);
        for (int i = 0; i < cases.length; i++) {
            AgentErrorCode expected = (AgentErrorCode) cases[i][0];
            @SuppressWarnings("unchecked")
            String out = ((java.util.function.Function<ActionTools, String>) cases[i][1]).apply(t);

            assertThat(errorOf(out)).as("case " + i).isEqualTo(expected.name());
            assertThat(out).doesNotContain(ghToken);
            assertThat(runs.completed.get(i).status()).as("case " + i).isEqualTo(AgentStepStatus.REJECTED);
            assertThat(runs.completed.get(i).code()).as("case " + i).isEqualTo(expected);
        }
        assertThat(t.draft()).isEmpty();
        assertThat(runs.started).hasSize(cases.length);
        assertThat(runs.started.toString()).doesNotContain(ghToken, "PRIVATE KEY");

        // a valid proposal after rejected ones is still accepted
        assertThat(t.createIssue("Valid", "Body")).contains("PROPOSED");
        assertThat(t.draft()).isPresent();
    }

    @Test
    void onlyOneProposalPerRunAndTheStepBudgetHolds() {
        ActionTools t = tools(2);

        assertThat(t.commentOnPr(PR, "First")).contains("PROPOSED");
        ActionDraft first = t.draft().orElseThrow();

        String second = t.createIssue("Second", "Body");
        assertThat(errorOf(second)).isEqualTo(AgentErrorCode.ACTION_ALREADY_PROPOSED.name());
        assertThat(runs.completed.get(1).status()).isEqualTo(AgentStepStatus.REJECTED);

        // budget exhausted: refused before any step is recorded
        String third = t.createIssue("Third", "Body");
        assertThat(errorOf(third)).isEqualTo(AgentErrorCode.STEP_LIMIT.name());
        assertThat(runs.started).extracting(RecordingRuns.Started::stepNo).containsExactly(1, 2);
        assertThat(runs.completed).hasSize(2);

        assertThat(t.draft()).containsSame(first);
        assertThat(first.type()).isEqualTo(ActionType.COMMENT_ON_PR);
    }

    @Test
    void aProposalThatCannotBeRecordedIsNotKept() {
        // the final step status cannot be written: fail closed
        runs.failComplete = true;
        ActionTools t = tools(3);
        assertThat(errorOf(t.createIssue("T", "Body"))).isEqualTo(AgentErrorCode.TOOL_FAILED.name());
        assertThat(t.draft()).isEmpty();
        assertThat(runs.started).hasSize(1);

        // the STARTED step cannot be written: nothing runs, nothing is completed
        runs.failComplete = false;
        runs.failStart = true;
        assertThat(errorOf(t.commentOnPr(PR, "Body"))).isEqualTo(AgentErrorCode.TOOL_FAILED.name());
        assertThat(t.draft()).isEmpty();
        assertThat(runs.completed).isEmpty();

        // once recording works again the (single) proposal is accepted
        runs.failStart = false;
        assertThat(t.createIssue("T", "Body")).contains("PROPOSED");
        assertThat(t.draft()).isPresent();
        assertThat(runs.completed).extracting(RecordingRuns.Completed::status).containsExactly(AgentStepStatus.OK);
    }
}
