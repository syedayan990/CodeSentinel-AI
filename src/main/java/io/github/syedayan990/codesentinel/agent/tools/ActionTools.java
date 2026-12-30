package io.github.syedayan990.codesentinel.agent.tools;

import io.github.syedayan990.codesentinel.action.ActionContentGuard;
import io.github.syedayan990.codesentinel.action.ActionDraft;
import io.github.syedayan990.codesentinel.action.ActionType;
import io.github.syedayan990.codesentinel.agent.AgentErrorCode;
import io.github.syedayan990.codesentinel.agent.AgentGuards;
import io.github.syedayan990.codesentinel.agent.AgentRunRepository;
import io.github.syedayan990.codesentinel.agent.AgentStepStatus;
import io.github.syedayan990.codesentinel.agent.StepBudget;
import io.github.syedayan990.codesentinel.agent.ToolInputException;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;

/**
 * The agent's two WRITE-PROPOSAL tools:
 *
 * <ul>
 *     <li>createIssue</li>
 *     <li>commentOnPr</li>
 * </ul>
 *
 * <p>Neither tool writes to GitHub.
 *
 * <p>A valid call creates an in-memory ActionDraft. The owning
 * AgentActionDrafter subsequently persists it as a PENDING approval.
 * The outbox worker is the only component allowed to post it after
 * explicit human approval.
 *
 * <p>The repository and PR are bound to the run's Context. The model
 * cannot choose another repository or PR.
 *
 * <p>Only one proposal is accepted per run.
 *
 * <p>Every tool invocation consumes a StepBudget unit and is recorded
 * through AgentRunRepository using allowlisted metadata only.
 * Proposal titles and bodies are never stored in the step metadata.
 */
public final class ActionTools {

    public static final String CREATE_ISSUE = "createIssue";
    public static final String COMMENT_ON_PR = "commentOnPr";

    private static final int MAX_WORKER_ID_LENGTH = 100;
    private static final int MAX_REPOSITORY_NAME_LENGTH = 500;

    private static final int ABSOLUTE_MAX_TITLE_CHARS = 256;
    private static final int ABSOLUTE_MAX_BODY_CHARS = 9_000;

    // ------------------------------------------------------------------
    // Run context
    // ------------------------------------------------------------------

    /**
     * Immutable, run-scoped facts.
     */
    public record Context(
            long userId,
            UUID runId,
            String workerId,
            String repoFullName,
            int prNumber
    ) {

        public Context {

            if (userId < 1) {
                throw new IllegalArgumentException(
                        "userId must be positive"
                );
            }

            if (prNumber < 1) {
                throw new IllegalArgumentException(
                        "prNumber must be positive"
                );
            }

            Objects.requireNonNull(runId, "runId");

            if (workerId == null
                    || workerId.isBlank()
                    || workerId.length() > MAX_WORKER_ID_LENGTH
                    || workerId.indexOf('\u0000') >= 0) {

                throw new IllegalArgumentException(
                        "Invalid workerId"
                );
            }

            if (repoFullName == null
                    || repoFullName.isBlank()
                    || repoFullName.length() > MAX_REPOSITORY_NAME_LENGTH
                    || repoFullName.indexOf('\u0000') >= 0) {

                throw new IllegalArgumentException(
                        "Invalid repository name"
                );
            }

            // Validate and retain the safe repository name.
            repoFullName = AgentGuards.safeRepoFullName(repoFullName);
        }
    }

    // ------------------------------------------------------------------
    // Internal functional interface
    // ------------------------------------------------------------------

    @FunctionalInterface
    private interface Body {

        ActionDraft run();
    }

    // ------------------------------------------------------------------
    // Dependencies and state
    // ------------------------------------------------------------------

    private final Context ctx;
    private final StepBudget steps;
    private final AgentRunRepository runs;
    private final JsonMapper json;

    private final int maxTitleChars;
    private final int maxBodyChars;

    /**
     * At most one proposal is retained.
     * <p>
     * Access is synchronized through execute() and draft().
     */
    private ActionDraft draft;

    // ------------------------------------------------------------------
    // Constructor
    // ------------------------------------------------------------------

    public ActionTools(
            Context ctx,
            StepBudget steps,
            AgentRunRepository runs,
            JsonMapper json,
            int maxTitleChars,
            int maxBodyChars
    ) {

        this.ctx = Objects.requireNonNull(ctx, "ctx");
        this.steps = Objects.requireNonNull(steps, "steps");
        this.runs = Objects.requireNonNull(runs, "runs");
        this.json = Objects.requireNonNull(json, "json");

        if (maxTitleChars < 1
                || maxTitleChars > ABSOLUTE_MAX_TITLE_CHARS) {

            throw new IllegalArgumentException(
                    "maxTitleChars must be between 1 and "
                            + ABSOLUTE_MAX_TITLE_CHARS
            );
        }

        if (maxBodyChars < 1
                || maxBodyChars > ABSOLUTE_MAX_BODY_CHARS) {

            throw new IllegalArgumentException(
                    "maxBodyChars must be between 1 and "
                            + ABSOLUTE_MAX_BODY_CHARS
            );
        }

        this.maxTitleChars = maxTitleChars;
        this.maxBodyChars = maxBodyChars;
    }

    // ------------------------------------------------------------------
    // CREATE ISSUE
    // ------------------------------------------------------------------

    @Tool(
            name = CREATE_ISSUE,
            description = "Proposes ONE new GitHub issue in the repository "
                    + "under review. Nothing is created now: a human must "
                    + "approve it. Outer whitespace is trimmed and the "
                    + "system adds its approval footer and marker. Call "
                    + "at most once."
    )
    public String createIssue(

            @ToolParam(
                    description = "Issue title: one line, plain text"
            )
            String title,

            @ToolParam(
                    description = "Issue body in Markdown: what is wrong, "
                            + "where (file and line), why it matters, "
                            + "and a suggested fix"
            )
            String body

    ) {

        Map<String, Object> input = new LinkedHashMap<>();

        input.put(
                "actionType",
                ActionType.CREATE_ISSUE.name()
        );

        input.put(
                "titleLength",
                title == null ? 0 : title.length()
        );

        input.put(
                "bodyLength",
                body == null ? 0 : body.length()
        );

        return execute(
                CREATE_ISSUE,
                input,
                () -> {

                    String normalizedTitle =
                            title == null ? "" : title.strip();

                    if (normalizedTitle.isEmpty()
                            || normalizedTitle.length() > maxTitleChars
                            || normalizedTitle.indexOf('\n') >= 0
                            || normalizedTitle.indexOf('\r') >= 0
                            || normalizedTitle.indexOf('\u0000') >= 0) {

                        throw new ToolInputException(
                                AgentErrorCode.INVALID_TITLE
                        );
                    }

                    checkBody(body);

                    // Invisible Unicode is refused before the secret check (raw title, not the
                    // stripped one, so nothing hidden at either end can slip through).
                    if (ActionContentGuard.containsHiddenText(title)
                            || ActionContentGuard.containsHiddenText(body)) {

                        throw new ToolInputException(
                                AgentErrorCode.HIDDEN_TEXT_IN_CONTENT
                        );
                    }

                    if (ActionContentGuard.containsSecret(normalizedTitle)
                            || ActionContentGuard.containsSecret(body)) {

                        throw new ToolInputException(
                                AgentErrorCode.SECRET_IN_CONTENT
                        );
                    }

                    return ActionDraft.of(
                            UUID.randomUUID(),
                            ActionType.CREATE_ISSUE,
                            normalizedTitle,
                            null,
                            body
                    );
                }
        );
    }

    // ------------------------------------------------------------------
    // COMMENT ON PR
    // ------------------------------------------------------------------

    @Tool(
            name = COMMENT_ON_PR,
            description = "Proposes ONE comment on the pull request under "
                    + "review. Nothing is posted now: a human must approve "
                    + "it. Outer whitespace is trimmed and the system adds "
                    + "its approval footer and marker. The PR number must "
                    + "match the current run. Call at most once."
    )
    public String commentOnPr(

            @ToolParam(
                    description = "Number of the pull request under review"
            )
            int prNumber,

            @ToolParam(
                    description = "Comment body in Markdown"
            )
            String body

    ) {

        Map<String, Object> input = new LinkedHashMap<>();

        input.put(
                "actionType",
                ActionType.COMMENT_ON_PR.name()
        );

        input.put(
                "prNumber",
                prNumber
        );

        input.put(
                "bodyLength",
                body == null ? 0 : body.length()
        );

        return execute(
                COMMENT_ON_PR,
                input,
                () -> {

                    if (prNumber != ctx.prNumber()) {

                        throw new ToolInputException(
                                AgentErrorCode.WRONG_PR
                        );
                    }

                    checkBody(body);

                    // Invisible Unicode is refused before the secret check.
                    if (ActionContentGuard.containsHiddenText(body)) {

                        throw new ToolInputException(
                                AgentErrorCode.HIDDEN_TEXT_IN_CONTENT
                        );
                    }

                    if (ActionContentGuard.containsSecret(body)) {

                        throw new ToolInputException(
                                AgentErrorCode.SECRET_IN_CONTENT
                        );
                    }

                    return ActionDraft.of(
                            UUID.randomUUID(),
                            ActionType.COMMENT_ON_PR,
                            null,
                            ctx.prNumber(),
                            body
                    );
                }
        );
    }

    // ------------------------------------------------------------------
    // Accepted proposal
    // ------------------------------------------------------------------

    /**
     * Returns the accepted proposal, if a tool call successfully
     * produced and recorded one.
     */
    public synchronized Optional<ActionDraft> draft() {

        return Optional.ofNullable(draft);
    }

    // ------------------------------------------------------------------
    // Tool execution
    // ------------------------------------------------------------------

    /**
     * Common execution pipeline.
     *
     * <p>Order:
     *
     * <ol>
     *     <li>Acquire step budget.</li>
     *     <li>Persist STARTED step metadata.</li>
     *     <li>Validate and construct proposal.</li>
     *     <li>Construct tool response.</li>
     *     <li>Persist final step status.</li>
     *     <li>Only then retain the proposal in memory.</li>
     * </ol>
     *
     * <p>A proposal is never retained if its step cannot be completed
     * successfully in the database.
     */
    private synchronized String execute(
            String tool,
            Map<String, Object> input,
            Body body
    ) {

        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(body, "body");

        // --------------------------------------------------------------
        // Step budget
        // --------------------------------------------------------------

        OptionalInt step = steps.tryAcquire();

        if (step.isEmpty()) {

            return error(
                    tool,
                    AgentErrorCode.STEP_LIMIT
            );
        }

        // --------------------------------------------------------------
        // Durable STARTED row
        // --------------------------------------------------------------

        final long stepId;

        try {

            stepId = runs.startStep(
                    ctx.runId(),
                    ctx.userId(),
                    ctx.workerId(),
                    step.getAsInt(),
                    tool,
                    input
            );

            if (stepId <= 0) {

                throw new IllegalStateException(
                        "Invalid step ID"
                );
            }

        } catch (RuntimeException e) {

            /*
             * Never accept a proposal when its STARTED step
             * could not be persisted.
             */
            return error(
                    tool,
                    AgentErrorCode.TOOL_FAILED
            );
        }

        // --------------------------------------------------------------
        // Execute proposal logic
        // --------------------------------------------------------------

        long started = System.nanoTime();

        AgentStepStatus status;
        AgentErrorCode code = null;

        String output;

        ActionDraft proposed = null;

        try {

            // Enforce one proposal per run.
            if (draft != null) {

                throw new ToolInputException(
                        AgentErrorCode.ACTION_ALREADY_PROPOSED
                );
            }

            proposed = body.run();

            if (proposed == null) {

                throw new IllegalStateException(
                        "Proposal body returned null"
                );
            }

            /*
             * Construct the success response before retaining
             * the proposal.
             *
             * If serialization fails, the catch block below clears
             * proposed and records TOOL_FAILED.
             */
            output = ok(tool);

            status = AgentStepStatus.OK;

        } catch (ToolInputException e) {

            proposed = null;

            status = AgentStepStatus.REJECTED;

            code = e.code();

            output = error(
                    tool,
                    code
            );

        } catch (RuntimeException e) {

            proposed = null;

            status = AgentStepStatus.ERROR;

            code = AgentErrorCode.TOOL_FAILED;

            output = error(
                    tool,
                    code
            );
        }

        // --------------------------------------------------------------
        // Persist final step result
        // --------------------------------------------------------------

        long durationMs =
                (System.nanoTime() - started) / 1_000_000;

        try {

            runs.completeStep(
                    stepId,
                    ctx.runId(),
                    ctx.workerId(),
                    status,
                    output.length(),
                    code,
                    durationMs
            );

        } catch (RuntimeException e) {

            /*
             * The step could not be finalized.
             *
             * Fail closed: do not retain the proposal.
             */
            return error(
                    tool,
                    AgentErrorCode.TOOL_FAILED
            );
        }

        // --------------------------------------------------------------
        // Retain proposal only after successful step completion
        // --------------------------------------------------------------

        if (status == AgentStepStatus.OK && proposed != null) {

            draft = proposed;
        }

        return output;
    }

    // ------------------------------------------------------------------
    // Body validation
    // ------------------------------------------------------------------

    private void checkBody(String body) {

        if (body == null || body.isBlank()) {

            throw new ToolInputException(
                    AgentErrorCode.INVALID_BODY
            );
        }

        /*
         * ActionDraft.withFooter() trims outer whitespace.
         * Validate the same normalized content length here.
         */
        String normalizedBody = body.strip();

        if (normalizedBody.length() > maxBodyChars
                || normalizedBody.indexOf('\u0000') >= 0) {

            throw new ToolInputException(
                    AgentErrorCode.INVALID_BODY
            );
        }
    }

    // ------------------------------------------------------------------
    // Success response
    // ------------------------------------------------------------------

    private String ok(String tool) {

        Map<String, Object> fields = new LinkedHashMap<>();

        fields.put(
                "tool",
                tool
        );

        fields.put(
                "status",
                "PROPOSED"
        );

        fields.put(
                "note",
                "Recorded for human approval; nothing was posted. "
                        + "Do not call any more tools. Reply DONE."
        );

        /*
         * Jackson serialization failure is handled by execute().
         * The proposal will not be retained in that case.
         */
        return json.writeValueAsString(fields);
    }

    // ------------------------------------------------------------------
    // Error response
    // ------------------------------------------------------------------

    private String error(
            String tool,
            AgentErrorCode code
    ) {

        AgentErrorCode safeCode = code == null
                ? AgentErrorCode.TOOL_FAILED
                : code;

        Map<String, Object> fields = new LinkedHashMap<>();

        fields.put(
                "tool",
                tool
        );

        fields.put(
                "status",
                "ERROR"
        );

        fields.put(
                "error",
                safeCode.name()
        );

        try {

            return json.writeValueAsString(fields);

        } catch (RuntimeException e) {

            /*
             * Fail-safe response.
             *
             * tool and safeCode are restricted values controlled
             * by this class, so no arbitrary user/model text is
             * interpolated into this fallback JSON.
             */
            return fallbackError(tool, safeCode);
        }
    }

    private static String fallbackError(
            String tool,
            AgentErrorCode code
    ) {

        String safeTool;

        if (CREATE_ISSUE.equals(tool)) {

            safeTool = CREATE_ISSUE;

        } else if (COMMENT_ON_PR.equals(tool)) {

            safeTool = COMMENT_ON_PR;

        } else {

            safeTool = "action";
        }

        return "{\"tool\":\""
                + safeTool
                + "\",\"status\":\"ERROR\",\"error\":\""
                + code.name()
                + "\"}";
    }
}