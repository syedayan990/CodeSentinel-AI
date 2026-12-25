package in.CodeSentinel.CodeSentinel_AI.guard;

import in.CodeSentinel.CodeSentinel_AI.guard.OutputGuard.RiskFlag;

import java.util.Objects;
import java.util.Set;

/**
 * When a human must explicitly confirm the risk ({@code "acknowledgeRisks": true}) before approving a write.
 *
 * <p>Every write already needs a human APPROVE (Part 8). This is the second key: the proposal was based on
 * repository text that tried to instruct the model or hid invisible characters, or the proposed text itself
 * carries a risk (external link, image beacon, @mention, instruction-like text, invisible characters).
 * {@link TaintLabel#UNTRUSTED_REPO_CONTENT} alone does not count: every action is based on repository content.
 *
 * <p>Both input sets must be non-null. Use empty sets when no labels or risks are present.
 */
public final class RiskPolicy {

    private RiskPolicy() {
    }

    public static boolean requiresAcknowledgement(Set<TaintLabel> taint, Set<RiskFlag> flags) {
        Objects.requireNonNull(taint, "taint must not be null");
        Objects.requireNonNull(flags, "risk flags must not be null");

        return taint.contains(TaintLabel.INJECTION_SUSPECTED)
                || taint.contains(TaintLabel.HIDDEN_TEXT)
                || !flags.isEmpty();
    }
}