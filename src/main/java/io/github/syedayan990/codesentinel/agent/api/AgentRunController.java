package io.github.syedayan990.codesentinel.agent.api;

import io.github.syedayan990.codesentinel.agent.AgentRunRepository;
import io.github.syedayan990.codesentinel.agent.AgentRunService;
import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimiter;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.UUID;

/**
 * Read-only PR review agent runs.
 *
 * <ul>
 *   <li>{@code POST /api/agent/runs}: 202 with the QUEUED run. Throttled by the existing per-user
 *       {@link ChatRateLimiter} before any lookup or paid work (agent runs share the chat quota).</li>
 *   <li>{@code GET /api/agent/runs/{id}}: the run and its steps. Another user's run, an unknown id and a
 *       malformed id are all the same 404.</li>
 * </ul>
 * Authentication is the existing JWT resource server; the user id is the token subject, exactly as
 * {@code ChatController} reads it. Errors use the existing {@code ApiException}/ProblemDetail conventions.
 */
@RestController
@RequestMapping("/api/agent/runs")
public class AgentRunController {

    private final AgentRunService service;
    private final ChatRateLimiter rateLimiter;
    private final JsonMapper json;

    public AgentRunController(AgentRunService service, ChatRateLimiter rateLimiter, JsonMapper json) {
        this.service = service;
        this.rateLimiter = rateLimiter;
        this.json = json;
    }

    @PostMapping
    public ResponseEntity<AgentRunResponse> create(@AuthenticationPrincipal Jwt jwt,
                                                   @Valid @RequestBody CreateAgentRunRequest request) {
        long userId = userIdFrom(jwt);
        rateLimiter.acquire(userId);
        // A run budget is passed only when given, so requests without one use the original call
        AgentRunRepository.RunRow run = request.maxTokens() == null
                ? service.start(userId, request.repoId(), request.goal(), request.prNumber(), request.maxSteps())
                : service.start(userId, request.repoId(), request.goal(), request.prNumber(), request.maxSteps(),
                        request.maxTokens());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(AgentRunResponse.of(run, List.of(), json));
    }

    @GetMapping("/{id}")
    public AgentRunResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable("id") String id) {
        long userId = userIdFrom(jwt);
        UUID runId = parse(id);
        AgentRunService.RunDetails details = service.get(userId, runId).orElseThrow(AgentRunController::notFound);
        // Read only after ownership was confirmed above; the query itself is also scoped to userId.
        return AgentRunResponse.of(details.run(), details.steps(), json, service.taintLabels(userId, runId));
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

    /** Same rule as ChatController: the subject must be a positive numeric user id, otherwise 401. */
    static long userIdFrom(Jwt jwt) {
        String subject = jwt == null ? null : jwt.getSubject();
        try {
            long id = Long.parseLong(subject);
            if (id > 0) {
                return id;
            }
        } catch (NumberFormatException ignored) {
            // fall through
        }
        throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Authentication token is invalid.");
    }
}
