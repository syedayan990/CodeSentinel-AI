package in.CodeSentinel.CodeSentinel_AI.action.api;

import in.CodeSentinel.CodeSentinel_AI.action.ApprovalService;
import in.CodeSentinel.CodeSentinel_AI.action.ApprovalStatus;
import in.CodeSentinel.CodeSentinel_AI.action.RiskAcknowledgementRequiredException;
import in.CodeSentinel.CodeSentinel_AI.action.ScopeUpgradeRequiredException;
import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Human approval API for agent-generated GitHub write proposals.
 *
 * <p>Endpoints:
 *
 * <ul>
 *     <li>GET /api/approvals?status=PENDING&runId=...</li>
 *     <li>GET /api/approvals/{id}</li>
 *     <li>POST /api/approvals/{id}</li>
 * </ul>
 *
 * <p>All reads and decisions are scoped to the authenticated user.
 *
 * <p>Repeating the same approval decision is idempotent.
 * An opposite decision is rejected by ApprovalService.
 *
 * <p>Malformed approval IDs and unknown or inaccessible approvals
 * use the same 404 response.
 *
 * <p>SCOPE_UPGRADE_REQUIRED returns an RFC 9457 ProblemDetail
 * response with requiredScope and upgradeUrl properties.
 */
@RestController
@RequestMapping("/api/approvals")
public class ApprovalController {

    private static final String APPROVAL_NOT_FOUND =
            "APPROVAL_NOT_FOUND";

    private static final String INVALID_STATUS =
            "INVALID_STATUS";

    private static final String INVALID_RUN_ID =
            "INVALID_RUN_ID";

    private final ApprovalService service;

    // ------------------------------------------------------------------
    // Constructor
    // ------------------------------------------------------------------

    public ApprovalController(ApprovalService service) {

        this.service = Objects.requireNonNull(
                service,
                "service"
        );
    }

    // ------------------------------------------------------------------
    // POST: approve or reject
    // ------------------------------------------------------------------

    /**
     * Approves or rejects a pending proposal.
     *
     * <p>Request:
     * <p>
     * {
     * "decision": "APPROVE"
     * }
     * <p>
     * or:
     * <p>
     * {
     * "decision": "REJECT"
     * }
     */
    @PostMapping("/{id}")
    public ApprovalService.DecisionResult decide(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable("id") String id,
            @Valid @RequestBody DecisionRequest request
    ) {

        long userId = userIdFrom(jwt);

        UUID approvalId = parseApprovalId(id);

        return service.decide(
                userId,
                approvalId,
                request.decision(),
                request.acknowledged()
        );
    }

    // ------------------------------------------------------------------
    // GET: one approval
    // ------------------------------------------------------------------

    /**
     * Returns one approval belonging to the authenticated user.
     *
     * <p>The response contains the exact proposed title and body,
     * together with the approval and execution state.
     */
    @GetMapping("/{id}")
    public ApprovalService.ApprovalView get(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable("id") String id
    ) {

        long userId = userIdFrom(jwt);

        UUID approvalId = parseApprovalId(id);

        return service.get(
                userId,
                approvalId
        );
    }

    // ------------------------------------------------------------------
    // GET: list approvals
    // ------------------------------------------------------------------

    /**
     * Lists approvals belonging to the authenticated user.
     *
     * <p>Optional filters:
     *
     * <ul>
     *     <li>status: PENDING, APPROVED, REJECTED or EXPIRED</li>
     *     <li>runId: valid UUID of the associated agent run</li>
     * </ul>
     *
     * <p>An absent or blank filter is treated as no filter.
     */
    @GetMapping
    public List<ApprovalService.ApprovalView> list(
            @AuthenticationPrincipal Jwt jwt,

            @RequestParam(
                    value = "status",
                    required = false
            )
            String status,

            @RequestParam(
                    value = "runId",
                    required = false
            )
            String runId
    ) {

        long userId = userIdFrom(jwt);

        ApprovalStatus approvalStatus =
                parseStatus(status);

        UUID agentRunId =
                parseRunId(runId);

        return service.list(
                userId,
                approvalStatus,
                agentRunId
        );
    }

    // ------------------------------------------------------------------
    // Scope-upgrade response
    // ------------------------------------------------------------------

    /**
     * Handles missing GitHub write permissions.
     *
     * <p>The client receives:
     *
     * <ul>
     *     <li>HTTP 409</li>
     *     <li>code</li>
     *     <li>requiredScope</li>
     *     <li>upgradeUrl</li>
     * </ul>
     *
     * <p>No approval decision is made when the scope check fails.
     */
    @ExceptionHandler(ScopeUpgradeRequiredException.class)
    public ResponseEntity<ProblemDetail> scopeUpgrade(
            ScopeUpgradeRequiredException exception
    ) {

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                exception.getStatus(),
                exception.getMessage()
        );

        problem.setTitle(
                exception.getCode()
        );

        problem.setProperty(
                "code",
                exception.getCode()
        );

        problem.setProperty(
                "requiredScope",
                exception.getRequiredScope()
        );

        problem.setProperty(
                "upgradeUrl",
                exception.getUpgradeUrl()
        );

        return ResponseEntity
                .status(exception.getStatus())
                .body(problem);
    }

    // ------------------------------------------------------------------
    // Risk-acknowledgement response (Part 9)
    // ------------------------------------------------------------------

    /**
     * Handles an APPROVE of a risky proposal without "acknowledgeRisks": true.
     *
     * <p>The client receives HTTP 409 with code, taintLabels and riskFlags
     * (sorted enum names only: no repository content, title or body).
     * No approval decision is made and nothing is queued.
     */
    @ExceptionHandler(RiskAcknowledgementRequiredException.class)
    public ResponseEntity<ProblemDetail> riskAcknowledgement(
            RiskAcknowledgementRequiredException exception
    ) {

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                exception.getStatus(),
                exception.getMessage()
        );

        problem.setTitle(
                exception.getCode()
        );

        problem.setProperty(
                "code",
                exception.getCode()
        );

        problem.setProperty(
                "taintLabels",
                exception.getTaintLabels()
        );

        problem.setProperty(
                "riskFlags",
                exception.getRiskFlags()
        );

        return ResponseEntity
                .status(exception.getStatus())
                .body(problem);
    }

    // ------------------------------------------------------------------
    // Authentication
    // ------------------------------------------------------------------

    /**
     * Extracts the authenticated database user ID from JWT subject.
     *
     * <p>The subject must be a positive numeric ID.
     */
    static long userIdFrom(Jwt jwt) {

        String subject = jwt == null
                ? null
                : jwt.getSubject();

        try {

            if (subject == null || subject.isBlank()) {
                throw new NumberFormatException(
                        "Missing subject"
                );
            }

            long id = Long.parseLong(subject);

            if (id > 0) {
                return id;
            }

        } catch (NumberFormatException ignored) {

            // Invalid or missing subject.
        }

        throw new ApiException(
                HttpStatus.UNAUTHORIZED,
                "INVALID_TOKEN",
                "Authentication token is invalid."
        );
    }

    // ------------------------------------------------------------------
    // Approval ID parsing
    // ------------------------------------------------------------------

    /**
     * Parses a canonical UUID for an approval path parameter.
     *
     * <p>Malformed IDs intentionally return the same 404 response
     * as unknown or inaccessible approval IDs.
     */
    private static UUID parseApprovalId(String id) {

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
                    APPROVAL_NOT_FOUND,
                    "Approval not found."
            );
        }
    }

    // ------------------------------------------------------------------
    // Status parsing
    // ------------------------------------------------------------------

    /**
     * Parses an optional approval status filter.
     */
    private static ApprovalStatus parseStatus(String status) {

        if (status == null || status.isBlank()) {
            return null;
        }

        try {

            return ApprovalStatus.valueOf(
                    status.strip().toUpperCase(Locale.ROOT)
            );

        } catch (IllegalArgumentException e) {

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    INVALID_STATUS,
                    "status must be one of PENDING, APPROVED, REJECTED, EXPIRED."
            );
        }
    }

    // ------------------------------------------------------------------
    // Run ID parsing
    // ------------------------------------------------------------------

    /**
     * Parses an optional agent run UUID filter.
     *
     * <p>Malformed values return HTTP 400 rather than silently
     * returning an empty approval list.
     */
    private static UUID parseRunId(String runId) {

        if (runId == null || runId.isBlank()) {
            return null;
        }

        String cleanId = runId.strip();

        try {

            UUID parsed = UUID.fromString(cleanId);

            if (!parsed.toString().equalsIgnoreCase(cleanId)) {
                throw new IllegalArgumentException(
                        "Non-canonical UUID"
                );
            }

            return parsed;

        } catch (IllegalArgumentException e) {

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    INVALID_RUN_ID,
                    "runId must be a valid UUID."
            );
        }
    }
}