package io.github.syedayan990.codesentinel.eval.answer;

import io.github.syedayan990.codesentinel.eval.answer.budget.BudgetGuard;
import io.github.syedayan990.codesentinel.eval.answer.budget.BudgetGuard.BudgetRefusedException;
import io.github.syedayan990.codesentinel.eval.answer.budget.BudgetGuard.CallBounds;
import io.github.syedayan990.codesentinel.eval.answer.budget.BudgetGuard.Decision;
import io.github.syedayan990.codesentinel.eval.answer.budget.BudgetGuard.Limits;
import io.github.syedayan990.codesentinel.eval.answer.checkpoint.EvalKey;
import io.github.syedayan990.codesentinel.eval.answer.pricing.PricingSnapshot;
import io.github.syedayan990.codesentinel.eval.answer.report.RunResult;
import io.github.syedayan990.codesentinel.rag.trace.RecordingRagTrace.PreCallListener;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.CallKind;
import io.github.syedayan990.codesentinel.rag.trace.UsageRecord;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.github.syedayan990.codesentinel.eval.answer.EvalFixtures.completed;
import static io.github.syedayan990.codesentinel.eval.answer.EvalFixtures.failedChat;
import static io.github.syedayan990.codesentinel.eval.answer.EvalFixtures.notCalled;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Test prices (made up): chat 2.00 in / 0.50 cached / 8.00 out, embedding 0.02 per 1M tokens.
 * Bounds: chat input 20000, output 1000, embedding input 2000, 2 HTTP attempts per logical call.
 * Unit worst case = 2 x (20000 x 2 + 1000 x 8)/1e6 + 2 x 2000 x 0.02/1e6 = 0.096 + 0.00008 = 0.09608.
 */
class BudgetGuardTest {

    private static final PricingSnapshot PRICES = PricingAndJsonTest.parse(PricingAndJsonTest.SNAPSHOT);
    private static final CallBounds BOUNDS = new CallBounds("chat-model", 20_000, 1000, "embed-model", 2_000, 2);
    private static final BigDecimal UNIT = new BigDecimal("0.09608");

    private static BudgetGuard guard(int calls, String usd) {
        BudgetGuard g = new BudgetGuard(new Limits(calls, new BigDecimal(usd)), BOUNDS, PRICES);
        return g;
    }

    private static BudgetGuard fresh() {
        BudgetGuard g = guard(100, "10");
        g.restoreFrom(List.of());
        return g;
    }

    private static EvalKey key(String q) {
        return new EvalKey(q, 1, "BLOCKING", 1);
    }

    /** Applies edits the way a checkpoint would deliver them (written and parsed as JSON). */
    private static RunResult edited(Map<String, Object> m) {
        return RunResult.fromMap(io.github.syedayan990.codesentinel.eval.answer.json.MiniJson.parseObject(
                io.github.syedayan990.codesentinel.eval.answer.json.MiniJson.write(m)));
    }

    private static void assertUsd(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "expected " + expected + " got " + actual);
    }

    @Test
    void refusesToExistWithoutPricesOrWhenOneUnitExceedsTheBudget() {
        assertUsd("0.09608", guard(100, "10").worstCaseUnitUsd());
        assertThrows(IllegalStateException.class, () -> new BudgetGuard(new Limits(10, BigDecimal.ONE),
                new CallBounds("unpriced-chat", 1, 1, "embed-model", 1, 1), PRICES));
        assertThrows(IllegalStateException.class, () -> new BudgetGuard(new Limits(10, BigDecimal.ONE),
                new CallBounds("chat-model", 1, 1, "unpriced-embed", 1, 1), PRICES));
        assertThrows(IllegalStateException.class, () -> guard(100, "0.09"));
        assertThrows(IllegalArgumentException.class, () -> new CallBounds("chat-model", 0, 1, "embed-model", 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new Limits(1, BigDecimal.ONE));
    }

    @Test
    void restorationIsRequiredAndHappensExactlyOnce() {
        BudgetGuard g = guard(100, "10");
        assertThrows(IllegalStateException.class, g::checkUnit);
        g.restoreFrom(List.of());
        assertThrows(IllegalStateException.class, () -> g.restoreFrom(List.of()));
        BudgetGuard other = guard(100, "10");
        other.restoreFrom(List.of());
        other.reserveUnit();
        assertThrows(IllegalStateException.class, () -> other.restoreFrom(List.of()));
    }

    @Test
    void completedAttemptIsChargedFromReportedUsage() {
        BudgetGuard g = fresh();
        BudgetGuard.Reservation r = g.reserveUnit();
        g.settle(r, completed(key("q1"), true, List.of("src/A.java"), true));
        // chat (1000 x 2 + 100 x 8)/1e6 = 0.0028; embedding 10 x 0.02/1e6 = 0.0000002
        assertUsd("0.0028002", g.spentUsdUpperBound());
        assertEquals(2, g.spentLogicalCalls());
        assertNull(g.stopDecision());
    }

    @Test
    void unknownUsageIsChargedAtTheWorstCaseOfEveryPossibleAttempt() {
        BudgetGuard g = fresh();
        g.settle(g.reserveUnit(), failedChat(key("q1"), 1));
        // chat bound 1500: (1500 x 2 + 1000 x 8)/1e6 = 0.011 per attempt, 1 attempt; embedding actual
        assertUsd("0.0110002", g.spentUsdUpperBound());
        BudgetGuard h = fresh();
        h.settle(h.reserveUnit(), failedChat(key("q1"), null));
        // unknown attempts -> the proven maximum (2)
        assertUsd("0.0220002", h.spentUsdUpperBound());
    }

    @Test
    void failedAttemptsBeforeASuccessAreChargedAtWorstCase() {
        BudgetGuard g = fresh();
        RunResult ok = completed(key("q1"), true, List.of(), true);
        Map<String, Object> m = new LinkedHashMap<>(ok.toMap());
        m.put("chatHttpAttempts", 2);
        g.settle(g.reserveUnit(), edited(m));
        // actual 0.0028 + one failed attempt (1500 x 2 + 1000 x 8)/1e6 = 0.011
        assertUsd("0.0138002", g.spentUsdUpperBound());
    }

    @Test
    void gateStoppedUnitHasNoChatCharge() {
        BudgetGuard g = fresh();
        g.settle(g.reserveUnit(), notCalled(key("q1")));
        assertUsd("0.0000002", g.spentUsdUpperBound());
        assertEquals(1, g.spentLogicalCalls());
    }

    @Test
    void unexpectedResponseModelIsNeverPricedAsTheConfiguredOne() {
        BudgetGuard g = fresh();
        Map<String, Object> m = new LinkedHashMap<>(completed(key("q1"), true, List.of(), true).toMap());
        m.put("responseModel", "chat-model-2099-01-01");
        g.settle(g.reserveUnit(), edited(m));
        assertEquals(Decision.STOP_UNPRICED_MODEL, g.stopDecision());
        assertEquals(Decision.STOP_UNPRICED_MODEL, g.checkUnit());
        // worst case for 1 attempt at bound 1500 (0.011) + embedding actual
        assertUsd("0.0110002", g.spentUsdUpperBound());
    }

    @Test
    void reportedUsageAboveItsBoundOrTooManyAttemptsStopsTheRun() {
        BudgetGuard g = fresh();
        Map<String, Object> m = new LinkedHashMap<>(completed(key("q1"), true, List.of(), true).toMap());
        m.put("chatInputTokenBound", 999);   // reported input was 1000
        g.settle(g.reserveUnit(), edited(m));
        assertEquals(Decision.STOP_BOUND_VIOLATED, g.stopDecision());

        BudgetGuard h = fresh();
        Map<String, Object> n = new LinkedHashMap<>(completed(key("q1"), true, List.of(), true).toMap());
        n.put("chatHttpAttempts", 3);
        h.settle(h.reserveUnit(), edited(n));
        assertEquals(Decision.STOP_BOUND_VIOLATED, h.stopDecision());
    }

    @Test
    void preCallListenerVetoesBeforeAnythingIsSent() {
        BudgetGuard g = fresh();
        BudgetGuard.Reservation r = g.reserveUnit();
        PreCallListener l = g.listener(r);
        assertDoesNotThrow(() -> l.beforeCall(CallKind.EMBEDDING, 2_000));
        assertDoesNotThrow(() -> l.beforeCall(CallKind.CHAT, 20_000));
        assertThrows(BudgetRefusedException.class, () -> l.beforeCall(CallKind.CHAT, 10));
        assertEquals(Decision.STOP_ACCOUNTING_ANOMALY, g.stopDecision());

        BudgetGuard h = fresh();
        BudgetGuard.Reservation r2 = h.reserveUnit();
        assertThrows(BudgetRefusedException.class, () -> h.listener(r2).beforeCall(CallKind.CHAT, 20_001));
        assertEquals(Decision.STOP_BOUND_VIOLATED, h.stopDecision());

        BudgetGuard k = fresh();
        BudgetGuard.Reservation r3 = k.reserveUnit();
        k.settleUnknown(r3);
        assertThrows(BudgetRefusedException.class, () -> k.listener(r3).beforeCall(CallKind.CHAT, 1));
        assertThrows(IllegalStateException.class, () -> k.settleUnknown(r3));
    }

    @Test
    void reservationsMustBeSettledInOrder() {
        BudgetGuard g = fresh();
        g.reserveUnit();
        assertThrows(IllegalStateException.class, g::reserveUnit);
    }

    private static Map<String, Object> ev(String type, String q, int attempt, Map<String, Object> result) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("type", type);
        e.put("questionId", q);
        e.put("repetition", BigDecimal.ONE);
        e.put("mode", "BLOCKING");
        e.put("attempt", BigDecimal.valueOf(attempt));
        if (result != null) {
            e.put("result", result);
        }
        return e;
    }

    @Test
    void restoreChargesResultsAndWorstCaseForInterruptedAndDanglingAttemptsOnce() {
        Map<String, Object> done = io.github.syedayan990.codesentinel.eval.answer.json.MiniJson.parseObject(
                io.github.syedayan990.codesentinel.eval.answer.json.MiniJson.write(
                        completed(key("q1"), true, List.of(), true).toMap()));
        List<Map<String, Object>> history = List.of(
                Map.of("type", "RUN_STARTED"),
                ev("STARTED", "q1", 1, null), ev("COMPLETED", "q1", 1, done),
                ev("STARTED", "q2", 1, null), ev("INTERRUPTED", "q2", 1, null),
                ev("STARTED", "q2", 2, null),                 // dangling
                Map.of("type", "RUN_RESUMED"));
        BudgetGuard g = guard(100, "10");
        g.restoreFrom(history);
        assertUsd("0.1949602", g.spentUsdUpperBound());   // 0.0028002 + 2 x 0.09608
        assertEquals(6, g.spentLogicalCalls());
        assertThrows(IllegalStateException.class, () -> g.restoreFrom(history));
        assertUsd("0.1949602", g.spentUsdUpperBound());
    }

    @Test
    void stopsBeforeAUnitThatCouldExceedTheBudget() {
        List<Map<String, Object>> twoDangling = List.of(Map.of("type", "RUN_STARTED"),
                ev("STARTED", "q1", 1, null), ev("STARTED", "q2", 1, null));
        BudgetGuard cost = guard(100, "0.25");
        cost.restoreFrom(twoDangling);   // 0.19216 spent; another worst unit would exceed 0.25
        assertEquals(Decision.STOP_COST_BUDGET, cost.checkUnit());
        assertThrows(BudgetRefusedException.class, cost::reserveUnit);

        BudgetGuard calls = guard(5, "10");
        calls.restoreFrom(twoDangling);  // 4 calls spent; a unit needs 2
        assertEquals(Decision.STOP_CALL_BUDGET, calls.checkUnit());
    }

    @Test
    void neverChargesZeroForMissingUsage() {
        BudgetGuard g = fresh();
        RunResult r = failedChat(key("q1"), 1);
        assertEquals(UsageRecord.missing(), r.chatUsage());
        g.settle(g.reserveUnit(), r);
        assertEquals(1, g.spentUsdUpperBound().compareTo(new BigDecimal("0.0000002")));
    }
}
