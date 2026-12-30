package io.github.syedayan990.codesentinel.agent.api;

import io.github.syedayan990.codesentinel.action.ActionRunService;
import io.github.syedayan990.codesentinel.agent.AgentRunRepository;
import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimiter;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Starts an ACTION run based on an existing REVIEW run.
 *
 * <p>Endpoint:
 * POST /api/agent/runs/{id}/actions
 *
 * <p>Returns HTTP 202 with the queued ACTION run.
 *
 * <p>The client can poll:
 * GET /api/agent/runs/{newId}
 *
 * <p>When the run reaches WAITING_APPROVAL, the proposal can be
 * retrieved using:
 * GET /api/approvals?runId={newId}
 *
 * <p>Requests are throttled using the shared per-user ChatRateLimiter.
 */
@RestController
@RequestMapping("/api/agent/runs")
public class ActionRunController {

    private static final String AGENT_RUN_NOT_FOUND =
            "AGENT_RUN_NOT_FOUND";

    private final ActionRunService service;
    private final ChatRateLimiter rateLimiter;
    private final JsonMapper json;

    // ------------------------------------------------------------------
    // Constructor
    // ------------------------------------------------------------------

    public ActionRunController(
            ActionRunService service,
            ChatRateLimiter rateLimiter,
            JsonMapper json
    ) {

        this.service = Objects.requireNonNull(service, "service");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter");
        this.json = Objects.requireNonNull(json, "json");
    }

    // ------------------------------------------------------------------
    // Create ACTION run
    // ------------------------------------------------------------------

    /**
     * Starts an ACTION run from the supplied source REVIEW run.
     *
     * <p>The authenticated user is obtained from the JWT.
     * No user ID is accepted from the request body.
     */
    @PostMapping("/{id}/actions")
    public ResponseEntity<AgentRunResponse> create(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable("id") String id,
            @Valid @RequestBody CreateActionRunRequest request
    ) {

        // --------------------------------------------------------------
        // Authenticate
        // --------------------------------------------------------------

        long userId = AgentRunController.userIdFrom(jwt);

        // --------------------------------------------------------------
        // Parse source run ID
        // --------------------------------------------------------------

        UUID sourceRunId = parseSourceRunId(id);

        // --------------------------------------------------------------
        // Rate limit
        // --------------------------------------------------------------

        /*
         * Apply the shared per-user limit before performing database
         * lookups or queue submission.
         */
        rateLimiter.acquire(userId);

        // --------------------------------------------------------------
        // Start ACTION run
        // --------------------------------------------------------------

        AgentRunRepository.RunRow run = service.start(
                userId,
                sourceRunId,
                request.goal()
        );

        // --------------------------------------------------------------
        // Return HTTP 202 Accepted
        // --------------------------------------------------------------

        AgentRunResponse response = AgentRunResponse.of(
                run,
                List.of(),
                json
        );

        return ResponseEntity
                .status(HttpStatus.ACCEPTED)
                .body(response);
    }

    // ------------------------------------------------------------------
    // UUID parsing
    // ------------------------------------------------------------------

    /**
     * Parses the source REVIEW run UUID.
     *
     * <p>Malformed and non-canonical values return
     * the same 404 response as an unknown source run.
     */
    private static UUID parseSourceRunId(String id) {

        try {

            UUID parsed = UUID.fromString(id);

            if (!parsed.toString().equalsIgnoreCase(id)) {

                throw new IllegalArgumentException(
                        "Non-canonical UUID"
                );
            }

            return parsed;

        } catch (IllegalArgumentException | NullPointerException e) {

            throw new ApiException(
                    HttpStatus.NOT_FOUND,
                    AGENT_RUN_NOT_FOUND,
                    "Agent run not found."
            );
        }
    }
}