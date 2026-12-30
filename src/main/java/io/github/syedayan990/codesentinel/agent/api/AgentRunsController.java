package io.github.syedayan990.codesentinel.agent.api;

import io.github.syedayan990.codesentinel.action.ApprovalDecision;
import io.github.syedayan990.codesentinel.action.ApprovalService;
import io.github.syedayan990.codesentinel.action.ApprovalStatus;
import io.github.syedayan990.codesentinel.agent.AgentRunRepository;
import io.github.syedayan990.codesentinel.agent.AgentRunStatus;
import io.github.syedayan990.codesentinel.agent.AgentWorker;
import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.repos.PageResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * The user's agent runs.
 *
 * <ul>
 *   <li>{@code GET /api/agent-runs?repoId=&status=&page=&size=}: newest first, summary fields only (no goal, prompt,
 *       code or model output). size 1..50 (default 20); an unknown status is 400 {@code INVALID_STATUS}.</li>
 *   <li>{@code POST /api/agent-runs/{id}/cancel}: cooperative cancel. QUEUED / RUNNING -> CANCELLED (a running review
 *       stops before its next step; nothing already sent to GitHub is undone). WAITING_APPROVAL -> the pending
 *       approval is rejected (the existing reject path), so it can never be executed. EXECUTING -> 409
 *       {@code RUN_EXECUTING} (the GitHub post is under way). Any other finished run -> 409 {@code RUN_FINISHED}.
 *       Already CANCELLED -> 200 (idempotent).</li>
 * </ul>
 * Another user's run, an unknown id and a run of a disconnected repository are all 404.
 */
@RestController
@RequestMapping("/api/agent-runs")
public class AgentRunsController {

    private static final Logger log = LoggerFactory.getLogger(AgentRunsController.class);

    static final int MAX_PAGE_SIZE = 50;

    private final AgentRunRepository runs;
    private final ApprovalService approvals;
    private final ObjectProvider<AgentWorker> worker;

    public AgentRunsController(AgentRunRepository runs, ApprovalService approvals, ObjectProvider<AgentWorker> worker) {
        this.runs = runs;
        this.approvals = approvals;
        this.worker = worker;
    }

    @GetMapping
    public PageResponse<AgentRunRepository.RunSummary> list(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) Long repoId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        long userId = AgentRunController.userIdFrom(jwt);
        PageResponse.check(page, size, MAX_PAGE_SIZE);
        AgentRunStatus s = parseStatus(status);
        List<AgentRunRepository.RunSummary> items = runs.listSummaries(userId, repoId, s, size, page * size);
        return new PageResponse<>(items, page, size, runs.countSummaries(userId, repoId, s));
    }

    @PostMapping("/{id}/cancel")
    public AgentRunRepository.RunSummary cancel(@AuthenticationPrincipal Jwt jwt, @PathVariable("id") String id) {
        long userId = AgentRunController.userIdFrom(jwt);
        UUID runId = parse(id);
        AgentRunRepository.RunSummary run = find(userId, runId);

        switch (run.status()) {
            case CANCELLED -> {
                return run;                                    // idempotent
            }
            case QUEUED, RUNNING -> {
                if (runs.cancelActive(runId, userId)) {
                    AgentWorker w = worker.getIfAvailable();
                    if (w != null) {
                        w.requestStop(runId);
                    }
                    log.info("Agent run cancelled by user userId={} runId={}", userId, runId);
                    return find(userId, runId);
                }
                // it finished (or moved on) between the read and the update: answer for its state now
                return conflictOrSame(find(userId, runId));
            }
            case WAITING_APPROVAL -> {
                approvals.list(userId, ApprovalStatus.PENDING, runId).forEach(a ->
                        approvals.decide(userId, a.id(), ApprovalDecision.REJECT, false));
                log.info("Agent run cancelled by user (pending approval rejected) userId={} runId={}", userId, runId);
                return conflictOrSame(find(userId, runId));
            }
            case EXECUTING -> throw new ApiException(HttpStatus.CONFLICT, "RUN_EXECUTING",
                    "The approved action is being posted to GitHub and can no longer be cancelled.");
            default -> throw finished();
        }
    }

    private static AgentRunRepository.RunSummary conflictOrSame(AgentRunRepository.RunSummary now) {
        if (now.status() == AgentRunStatus.CANCELLED) {
            return now;
        }
        throw now.status() == AgentRunStatus.EXECUTING
                ? new ApiException(HttpStatus.CONFLICT, "RUN_EXECUTING",
                "The approved action is being posted to GitHub and can no longer be cancelled.")
                : finished();
    }

    /** The run as a summary, only if it is the user's and its repository is not disconnected. */
    private AgentRunRepository.RunSummary find(long userId, UUID runId) {
        return runs.findSummary(userId, runId).orElseThrow(AgentRunsController::notFound);
    }

    private static AgentRunStatus parseStatus(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        try {
            return AgentRunStatus.valueOf(status.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_STATUS", "Unknown agent run status.");
        }
    }

    private static UUID parse(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw notFound();
        }
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "AGENT_RUN_NOT_FOUND", "Agent run not found.");
    }

    private static ApiException finished() {
        return new ApiException(HttpStatus.CONFLICT, "RUN_FINISHED", "This agent run has already finished.");
    }
}
