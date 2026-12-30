package io.github.syedayan990.codesentinel.agent.review;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * The review exactly as the model returned it: UNTRUSTED. Never persisted as-is; it is only an input to
 * {@link FindingValidator}, which produces the {@link ReviewReport} that may be stored. Unknown fields
 * (for example a model-supplied "fileInPr" flag) are ignored rather than trusted.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ReviewResult(String summary, List<Finding> findings) {

    public ReviewResult {
        findings = findings == null ? List.of() : java.util.Collections.unmodifiableList(new java.util.ArrayList<>(findings));
    }

    /** One untrusted finding. {@code line} is null for a file-level finding. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Finding(
            String file,
            Integer line,
            String severity,
            String title,
            String explanation,
            String suggestion
    ) {
    }
}
