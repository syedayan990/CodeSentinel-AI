package io.github.syedayan990.codesentinel.agent.review;

import java.util.List;
import java.util.Map;

/**
 * A validated review: the only review shape that may be persisted to {@code agent_runs.result}.
 * Every field is either bounded model text that passed {@link FindingValidator} or metadata computed from
 * trusted application data. It never contains a diff, source code or credentials.
 */
public record ReviewReport(
        String summary,
        List<ValidatedFinding> findings,
        Validation validation
) {

    public ReviewReport {
        findings = List.copyOf(findings);
    }

    public enum Severity { LOW, MEDIUM, HIGH, CRITICAL }

    /** LINE: the line is one of the lines the PR added to the file. FILE: a file-level finding. */
    public enum Scope { LINE, FILE }

    public record ValidatedFinding(
            String file,
            Integer line,
            Scope scope,
            Severity severity,
            String title,
            String explanation,
            String suggestion
    ) {
    }

    /**
     * Computed by the application, never by the model.
     *
     * @param received        findings the model returned (including null entries)
     * @param accepted        findings kept
     * @param rejected        rejected findings by reason
     * @param summaryTruncated the summary was cut to the length limit
     */
    public record Validation(int received, int accepted, Map<String, Integer> rejected, boolean summaryTruncated) {

        public Validation {
            rejected = Map.copyOf(rejected);
        }
    }
}
