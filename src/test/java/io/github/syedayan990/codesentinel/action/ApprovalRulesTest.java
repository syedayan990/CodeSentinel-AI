package io.github.syedayan990.codesentinel.action;

import org.junit.jupiter.api.Test;

import static io.github.syedayan990.codesentinel.action.ApprovalDecision.APPROVE;
import static io.github.syedayan990.codesentinel.action.ApprovalDecision.REJECT;
import static io.github.syedayan990.codesentinel.action.ApprovalRules.Outcome.ALREADY_DONE;
import static io.github.syedayan990.codesentinel.action.ApprovalRules.Outcome.APPLY;
import static io.github.syedayan990.codesentinel.action.ApprovalRules.Outcome.CONFLICT;
import static io.github.syedayan990.codesentinel.action.ApprovalRules.Outcome.EXPIRED;
import static io.github.syedayan990.codesentinel.action.ApprovalRules.evaluate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Pure approval decision rules (offline). */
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
