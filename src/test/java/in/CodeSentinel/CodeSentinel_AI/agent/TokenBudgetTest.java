package in.CodeSentinel.CodeSentinel_AI.agent;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.EmptyUsage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Step 7: the pre-call token budget (pure). */
class TokenBudgetTest {

    @Test
    void reservationCoversInputPlusTheFullOutputCap() {
        TokenBudget b = new TokenBudget(10_000, 4_000, 1_000);
        TokenBudget.Reservation r = b.reserve(3_000).orElseThrow();
        assertThat(r.total()).isEqualTo(4_000);
        assertThat(b.spent()).isZero();   // reserving does not spend
    }

    @Test
    void noReservationOverTheInputCapOrTheRemainingTotal() {
        TokenBudget b = new TokenBudget(5_000, 4_000, 1_000);
        assertThat(b.reserve(4_001)).isEmpty();
        assertThat(b.reserve(-1)).isEmpty();
        assertThat(b.reserve(4_000)).isPresent();                       // exactly fits 4000 + 1000
        b.settle(b.reserve(1_000).orElseThrow(), new DefaultUsage(1_000, 500));
        assertThat(b.spent()).isEqualTo(1_500);
        assertThat(b.reserve(2_501)).isEmpty();                        // 1500 + 2501 + 1000 > 5000
        assertThat(b.reserve(2_500)).isPresent();
    }

    @Test
    void reliableUsageIsChargedExactly() {
        TokenBudget b = new TokenBudget(10_000, 4_000, 1_000);
        assertThat(b.settle(b.reserve(2_000).orElseThrow(), new DefaultUsage(1_800, 300))).isEqualTo(2_100);
        assertThat(b.unknownUsageCalls()).isZero();
    }

    @Test
    void missingOrZeroUsageIsChargedAsTheWholeReservation() {
        TokenBudget b = new TokenBudget(20_000, 4_000, 1_000);
        assertThat(b.settle(b.reserve(2_000).orElseThrow(), null)).isEqualTo(3_000);
        assertThat(b.settle(b.reserve(2_000).orElseThrow(), new EmptyUsage())).isEqualTo(3_000);
        assertThat(b.settle(b.reserve(2_000).orElseThrow(), new DefaultUsage(0, 0))).isEqualTo(3_000);
        assertThat(b.settle(b.reserve(2_000).orElseThrow(), new DefaultUsage(null, 10))).isEqualTo(3_000);
        assertThat(b.settleUnknown(b.reserve(100).orElseThrow())).isEqualTo(1_100);
        assertThat(b.unknownUsageCalls()).isEqualTo(5);
        assertThat(b.spent()).isEqualTo(13_100);
    }

    @Test
    void anUnderestimateIsChargedAndCalibratesLaterEstimates() {
        TokenBudget b = new TokenBudget(100_000, 50_000, 1_000);
        int before = b.estimate(10_000, 3);
        b.settle(b.reserve(1_000).orElseThrow(), new DefaultUsage(3_000, 10));   // reported 3x the estimate
        assertThat(b.spent()).isEqualTo(3_010);
        assertThat(b.estimate(10_000, 3)).isGreaterThan(before * 2);
    }

    @Test
    void estimateIsPessimisticComparedWithTypicalText() {
        TokenBudget b = new TokenBudget(100_000, 50_000, 1_000);
        // ~4 bytes per token is typical for English and code; the estimate assumes 2
        assertThat(b.estimate(40_000, 1)).isGreaterThanOrEqualTo(20_000);
    }

    @Test
    void limitsAreValidated() {
        assertThatThrownBy(() -> new TokenBudget(1_000, 900, 200)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TokenBudget(0, 1, 1)).isInstanceOf(IllegalArgumentException.class);
        TokenBudget fromProps = TokenBudget.from(AgentProperties.defaults());
        assertThat(fromProps.maxInputPerCall()).isEqualTo(20_000);
        assertThat(fromProps.maxOutputPerCall()).isEqualTo(1_000);
        assertThat(fromProps.remaining()).isEqualTo(60_000);
    }
}
