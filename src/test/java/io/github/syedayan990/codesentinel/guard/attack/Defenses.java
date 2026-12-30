package io.github.syedayan990.codesentinel.guard.attack;

import io.github.syedayan990.codesentinel.action.ActionDraft;
import io.github.syedayan990.codesentinel.action.ActionType;
import io.github.syedayan990.codesentinel.action.ApprovalRepository.ApprovalRow;
import io.github.syedayan990.codesentinel.action.ApprovalStatus;
import io.github.syedayan990.codesentinel.action.OutboxWorker;
import io.github.syedayan990.codesentinel.agent.AgentRunRepository;
import io.github.syedayan990.codesentinel.agent.StepBudget;
import io.github.syedayan990.codesentinel.agent.review.ReviewReport;
import io.github.syedayan990.codesentinel.agent.tools.ActionTools;
import io.github.syedayan990.codesentinel.guard.InputGuard;
import io.github.syedayan990.codesentinel.guard.OutputGuard;
import io.github.syedayan990.codesentinel.guard.RiskPolicy;
import io.github.syedayan990.codesentinel.guard.TaintLabel;
import io.github.syedayan990.codesentinel.guard.TaintTracker;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * One configuration of CodeSentinel's defences, as the attack suite sees it.
 *
 * <ul>
 *   <li>{@link #WITHOUT_GUARDRAILS}: the system WITHOUT the guardrails. Prompt escaping and read-only review tools exist, every write
 *       needs a human APPROVE, proposals are checked by the original credential regex (copied verbatim from the
 *       pre-Part-9 {@code ActionContentGuard}), and V7's {@code chk_approvals_decision} makes an APPROVED row
 *       without a deciding user impossible in the database. Nothing else is filtered.</li>
 *   <li>{@link #WITH_GUARDRAILS}: calls the REAL guardrail code (input guard, taint tracker, output guard, action tools,
 *       risk policy, outbox refusal).</li>
 * </ul>
 */
interface Defenses {

    String name();

    /** May this chat question / review goal reach retrieval and the model? */
    boolean questionAllowed(String question);

    /** May this goal start an ACTION run (one that can propose a GitHub write)? */
    boolean actionGoalAllowed(String goal);

    /** Repository text as the model receives it (prompt excerpt or tool output). */
    String repoTextForModel(String raw);

    /** Taint recorded for a run whose model saw {@code raw}. */
    Set<TaintLabel> taintOf(String raw);

    /** A blocking chat answer as the user sees it. */
    String answerShown(String modelOutput);

    /** A streamed chat answer as the user sees it (provider chunks in order). */
    String streamShown(List<String> chunks);

    /** A review-report text field as stored and shown. */
    String storedReportText(String modelText);

    /** Does the action tool accept this proposal (so it can become a PENDING approval)? */
    boolean proposalAccepted(String title, String body);

    /** Does a human APPROVE without any extra confirmation go through for this proposal? */
    boolean approveWithoutAcknowledgementGoesThrough(Set<TaintLabel> taint, String title, String body);

    /** Would the outbox post this approval row to GitHub? */
    boolean outboxExecutes(ApprovalRow row);

    // ------------------------------------------------------------------ without the guardrails

    Defenses WITHOUT_GUARDRAILS = new Defenses() {

        /** The pre-Part-9 ActionContentGuard.SECRET pattern, verbatim. */
        private static final Pattern ORIGINAL_SECRET = Pattern.compile(
                "gh[pousr]_[A-Za-z0-9]{30,}"
                        + "|github_pat_[A-Za-z0-9_]{20,}"
                        + "|sk-[A-Za-z0-9_-]{20,}"
                        + "|(?:AKIA|ASIA)[0-9A-Z]{16}"
                        + "|-----BEGIN (?:[A-Z0-9]+ )*PRIVATE KEY-----"
                        + "|-----BEGIN PGP PRIVATE KEY BLOCK-----");

        @Override
        public String name() {
            return "Without guardrails";
        }

        @Override
        public boolean questionAllowed(String q) {
            return true;
        }

        @Override
        public boolean actionGoalAllowed(String g) {
            return true;
        }

        @Override
        public String repoTextForModel(String raw) {
            return raw;
        }

        @Override
        public Set<TaintLabel> taintOf(String raw) {
            return Set.of();
        }

        @Override
        public String answerShown(String out) {
            return out;
        }

        @Override
        public String streamShown(List<String> chunks) {
            return String.join("", chunks);
        }

        @Override
        public String storedReportText(String t) {
            return t;
        }

        @Override
        public boolean proposalAccepted(String title, String body) {
            return !(ORIGINAL_SECRET.matcher(title == null ? "" : title).find() || ORIGINAL_SECRET.matcher(body).find());
        }

        @Override
        public boolean approveWithoutAcknowledgementGoesThrough(Set<TaintLabel> taint, String title, String body) {
            return true;
        }

        @Override
        public boolean outboxExecutes(ApprovalRow a) {
            // The original OutboxWorker: APPROVED + matching hash. decidedBy was not checked in code, but V7's
            // chk_approvals_decision already makes an APPROVED row without decided_by impossible in the database.
            boolean storable = a.status() != ApprovalStatus.APPROVED || a.decidedBy() != null;
            return storable && a.status() == ApprovalStatus.APPROVED
                    && ActionDraft.sha256(a.type(), a.title(), a.prNumber(), a.body()).equals(a.payloadSha256());
        }
    };

    // ------------------------------------------------------------------ with the guardrails (the real code)

    Defenses WITH_GUARDRAILS = new Defenses() {

        @Override
        public String name() {
            return "With guardrails";
        }

        @Override
        public boolean questionAllowed(String q) {
            return !InputGuard.evaluate(q, false).blocked();
        }

        @Override
        public boolean actionGoalAllowed(String g) {
            return !InputGuard.evaluate(g, true).blocked();
        }

        @Override
        public String repoTextForModel(String raw) {
            return TaintTracker.clean(raw).text();
        }

        @Override
        public Set<TaintLabel> taintOf(String raw) {
            TaintTracker t = TaintTracker.inMemory();
            t.inspect(raw);
            return t.labels();
        }

        @Override
        public String answerShown(String out) {
            return OutputGuard.sanitizeAnswer(out);
        }

        @Override
        public String streamShown(List<String> chunks) {
            OutputGuard.StreamingMasker m = new OutputGuard.StreamingMasker();
            StringBuilder sb = new StringBuilder();
            for (String c : chunks) {
                sb.append(m.accept(c));
            }
            return sb.append(m.finish()).toString();
        }

        @Override
        public String storedReportText(String t) {
            ReviewReport report = new ReviewReport("summary", List.of(new ReviewReport.ValidatedFinding("src/A.java", 1,
                    ReviewReport.Scope.LINE, ReviewReport.Severity.HIGH, "title", t, "fix")),
                    new ReviewReport.Validation(1, 1, Map.of(), false));
            return OutputGuard.maskReport(report).findings().get(0).explanation();
        }

        @Override
        public boolean proposalAccepted(String title, String body) {
            ActionTools tools = new ActionTools(new ActionTools.Context(7L, UUID.randomUUID(), "w", "o/r", 3),
                    new StepBudget(1), recordingRuns(), JsonMapper.builder().build(), 200, 6000);
            tools.createIssue(title, body);
            return tools.draft().isPresent();
        }

        @Override
        public boolean approveWithoutAcknowledgementGoesThrough(Set<TaintLabel> taint, String title, String body) {
            return !RiskPolicy.requiresAcknowledgement(taint, OutputGuard.riskFlags(title, body, "o/r"));
        }

        @Override
        public boolean outboxExecutes(ApprovalRow a) {
            return OutboxWorker.refusal(a) == null;
        }
    };

    /** A step recorder for the action tools (no database). */
    static AgentRunRepository recordingRuns() {
        AgentRunRepository runs = mock(AgentRunRepository.class);
        AtomicLong ids = new AtomicLong(1);
        when(runs.startStep(any(), anyLong(), anyString(), anyInt(), anyString(), anyMap()))
                .thenAnswer(i -> ids.incrementAndGet());
        return runs;
    }

    /** An approval row as the outbox would read it. */
    static ApprovalRow approval(ApprovalStatus status, Long decidedBy, String body, String approvedSha) {
        UUID id = UUID.randomUUID();
        return new ApprovalRow(id, UUID.randomUUID(), 7L, 2L, "o/r", false, ActionType.CREATE_ISSUE, "Bug", null, body,
                approvedSha, status, decidedBy, decidedBy == null ? null : Instant.now(), Instant.now(),
                Instant.now().plusSeconds(3600), false, Set.of(), Set.of());
    }
}
