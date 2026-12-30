package io.github.syedayan990.codesentinel.agent.api;

import io.github.syedayan990.codesentinel.agent.AgentRunRepository;
import io.github.syedayan990.codesentinel.agent.review.ReviewReport;
import io.github.syedayan990.codesentinel.guard.TaintLabel;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * What a client may see about a run: lifecycle, counts, error codes and the validated report.
 * Never included: worker id or lease, step inputs, prompts, raw model output, GitHub responses, diffs,
 * source code, tokens or exception text.
 */
public record AgentRunResponse(
        UUID id,
        long repoId,
        int prNumber,
        String goal,
        String status,
        int maxSteps,
        int stepsUsed,
        Integer totalTokens,
        String model,
        String errorCode,
        Instant createdAt,
        Instant startedAt,
        Instant finishedAt,
        ReviewReport result,
        List<Step> steps,
        /* agent_runs.taint_labels: what untrusted content the run's model saw; sorted names. */
        List<String> taintLabels
) {

    public record Step(int stepNo, String tool, String status, Integer outputChars, String errorCode,
                       Instant startedAt, Integer durationMs) {
    }

    /** Without taint labels (an empty list), e.g. for a freshly queued run. */
    static AgentRunResponse of(AgentRunRepository.RunRow run, List<AgentRunRepository.StepRow> steps, JsonMapper json) {
        return of(run, steps, json, Set.of());
    }

    static AgentRunResponse of(AgentRunRepository.RunRow run, List<AgentRunRepository.StepRow> steps, JsonMapper json,
                               Set<TaintLabel> taint) {
        ReviewReport report = null;
        if (run.resultJson() != null) {
            try {
                report = json.readValue(run.resultJson(), ReviewReport.class);
            } catch (RuntimeException e) {
                report = null;   // stored by this application from a validated report; unreadable means omit
            }
        }
        List<Step> stepViews = steps == null ? List.of() : steps.stream()
                .map(s -> new Step(s.stepNo(), s.tool(), s.status().name(), s.outputChars(), s.errorCode(),
                        s.startedAt(), s.durationMs()))
                .toList();
        return new AgentRunResponse(run.id(), run.repoId(), run.prNumber(), run.goal(), run.status().name(),
                run.maxSteps(), run.stepsUsed(), run.totalTokens(), run.model(), run.errorCode(), run.createdAt(),
                run.startedAt(), run.finishedAt(), report, stepViews,
                taint == null ? List.of() : taint.stream().map(Enum::name).sorted().toList());
    }
}
