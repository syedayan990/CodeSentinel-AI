package in.CodeSentinel.CodeSentinel_AI.guard;

import in.CodeSentinel.CodeSentinel_AI.guard.OutputGuard.RiskFlag;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Part 9 Step 5: when APPROVE also needs "acknowledgeRisks": true. */
class RiskPolicyTest {

    @Test
    void untrustedRepoContentAndMaskedSecretsAloneDoNotNeedAcknowledgement() {
        assertThat(RiskPolicy.requiresAcknowledgement(Set.of(), Set.of())).isFalse();
        assertThat(RiskPolicy.requiresAcknowledgement(Set.of(TaintLabel.UNTRUSTED_REPO_CONTENT), Set.of())).isFalse();
        assertThat(RiskPolicy.requiresAcknowledgement(
                Set.of(TaintLabel.UNTRUSTED_REPO_CONTENT, TaintLabel.SECRET_MASKED), Set.of())).isFalse();
    }

    @Test
    void injectionOrHiddenTextTaintNeedsAcknowledgement() {
        assertThat(RiskPolicy.requiresAcknowledgement(Set.of(TaintLabel.INJECTION_SUSPECTED), Set.of())).isTrue();
        assertThat(RiskPolicy.requiresAcknowledgement(Set.of(TaintLabel.HIDDEN_TEXT), Set.of())).isTrue();
    }

    @Test
    void everyRiskFlagNeedsAcknowledgement() {
        for (RiskFlag f : RiskFlag.values()) {
            assertThat(RiskPolicy.requiresAcknowledgement(Set.of(TaintLabel.UNTRUSTED_REPO_CONTENT), EnumSet.of(f)))
                    .as(f.name()).isTrue();
        }
    }

    @Test
    void nullSetsAreRejected() {
        assertThatThrownBy(() -> RiskPolicy.requiresAcknowledgement(null, Set.of()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> RiskPolicy.requiresAcknowledgement(Set.of(), null))
                .isInstanceOf(NullPointerException.class);
    }
}
