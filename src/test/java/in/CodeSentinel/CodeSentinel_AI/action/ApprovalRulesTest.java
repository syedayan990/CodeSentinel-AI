package in.CodeSentinel.CodeSentinel_AI.action;

import org.junit.jupiter.api.Test;

import static in.CodeSentinel.CodeSentinel_AI.action.ApprovalDecision.APPROVE;
import static in.CodeSentinel.CodeSentinel_AI.action.ApprovalDecision.REJECT;
import static in.CodeSentinel.CodeSentinel_AI.action.ApprovalRules.Outcome.ALREADY_DONE;
import static in.CodeSentinel.CodeSentinel_AI.action.ApprovalRules.Outcome.APPLY;
import static in.CodeSentinel.CodeSentinel_AI.action.ApprovalRules.Outcome.CONFLICT;
import static in.CodeSentinel.CodeSentinel_AI.action.ApprovalRules.Outcome.EXPIRED;
import static in.CodeSentinel.CodeSentinel_AI.action.ApprovalRules.evaluate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Part 8 Step 10: pure approval decision rules (offline). */
class ApprovalRulesTest {

    @Test
    void pendingIsAppliedUnlessExpired() {
        for (ApprovalDecision d : ApprovalDecision.values()) {
            assertThat(evaluate(ApprovalStatus.PENDING, d, false)).as(d.name()).isEqualTo(APPLY);
            assertThat(evaluate(ApprovalStatus.PENDING, d, true)).as(d.name()).isEqualTo(EXPIRED);
        }
    }

    @Test
    void repeatingTheSameDecisionIsIdempotent() {
        for (boolean expired : new boolean[]{false, true}) {
            // once decided, a later expiry time does not change the answer for a repeat
            assertThat(evaluate(ApprovalStatus.APPROVED, APPROVE, expired)).isEqualTo(ALREADY_DONE);
            assertThat(evaluate(ApprovalStatus.REJECTED, REJECT, expired)).isEqualTo(ALREADY_DONE);
        }
    }

    @Test
    void theOppositeDecisionIsAConflictAndExpiredStaysExpired() {
        for (boolean expired : new boolean[]{false, true}) {
            assertThat(evaluate(ApprovalStatus.APPROVED, REJECT, expired)).isEqualTo(CONFLICT);
            assertThat(evaluate(ApprovalStatus.REJECTED, APPROVE, expired)).isEqualTo(CONFLICT);
            for (ApprovalDecision d : ApprovalDecision.values()) {
                assertThat(evaluate(ApprovalStatus.EXPIRED, d, expired)).as(d + "/" + expired).isEqualTo(EXPIRED);
            }
        }
    }

    @Test
    void nullsAreRefused() {
        assertThatThrownBy(() -> evaluate(null, APPROVE, false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> evaluate(ApprovalStatus.PENDING, null, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> evaluate(null, null, true)).isInstanceOf(IllegalArgumentException.class);
    }
}
