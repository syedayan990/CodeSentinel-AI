package io.github.syedayan990.codesentinel.action;

/**
 * Pure approval decision rules (no database or external I/O).
 * <p>
 * Repeating the same decision is idempotent.
 * Applying the opposite decision to an already decided approval is a conflict.
 * An expired approval cannot be decided.
 */
public final class ApprovalRules {

    public enum Outcome {
        /**
         * PENDING and not expired: apply the decision.
         */
        APPLY,

        /**
         * The same decision was already applied; return the stored state.
         */
        ALREADY_DONE,

        /**
         * The opposite decision was already applied.
         */
        CONFLICT,

        /**
         * The approval has expired and can no longer be decided.
         */
        EXPIRED
    }

    private ApprovalRules() {
        throw new AssertionError("Utility class must not be instantiated");
    }

    public static Outcome evaluate(
            ApprovalStatus current,
            ApprovalDecision decision,
            boolean expired) {

        if (current == null || decision == null) {
            throw new IllegalArgumentException(
                    "status and decision are required"
            );
        }

        return switch (current) {
            case PENDING -> expired ? Outcome.EXPIRED : Outcome.APPLY;

            case APPROVED -> decision == ApprovalDecision.APPROVE
                    ? Outcome.ALREADY_DONE
                    : Outcome.CONFLICT;

            case REJECTED -> decision == ApprovalDecision.REJECT
                    ? Outcome.ALREADY_DONE
                    : Outcome.CONFLICT;

            case EXPIRED -> Outcome.EXPIRED;
        };
    }
}