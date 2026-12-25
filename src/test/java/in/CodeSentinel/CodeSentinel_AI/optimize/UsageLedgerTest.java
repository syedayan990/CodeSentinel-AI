package in.CodeSentinel.CodeSentinel_AI.optimize;

import in.CodeSentinel.CodeSentinel_AI.budget.BudgetUnavailableException;
import in.CodeSentinel.CodeSentinel_AI.budget.DailyBudgetExceededException;
import in.CodeSentinel.CodeSentinel_AI.budget.DailyTokenLedger;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.LocalDate;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Part 10: {@link UsageLedger} is only a view of the one shared {@link DailyTokenLedger}: every call is delegated,
 * failures are never swallowed (fail closed), and it holds no counter or Redis state of its own.
 */
class UsageLedgerTest {

    private static final long USER = 7L;

    @Test
    void everyOperationGoesToTheSharedLedger() {
        DailyTokenLedger shared = mock(DailyTokenLedger.class);
        DailyTokenLedger.Reservation r = new DailyTokenLedger.Reservation("r-1", USER, LocalDate.of(2026, 12, 26), 900);
        when(shared.enabled()).thenReturn(true);
        when(shared.reserve(USER, 900, "chat")).thenReturn(r);
        UsageLedger ledger = new UsageLedger(shared);

        assertThat(ledger.ledger()).isSameAs(shared);
        assertThat(ledger.enabled()).isTrue();
        ledger.requireAvailable(USER);
        assertThat(ledger.reserve(USER, 900, "chat")).isSameAs(r);
        ledger.settle(r, 750);
        ledger.settleUnknown(r);

        verify(shared).enabled();
        verify(shared).requireAvailable(USER);
        verify(shared).reserve(USER, 900, "chat");
        verify(shared).settle(r, 750);
        verify(shared).settleUnknown(r);
        verifyNoMoreInteractions(shared);
    }

    @Test
    void budgetRefusalsAndStoreOutagesAreNeverSwallowed() {
        DailyTokenLedger shared = mock(DailyTokenLedger.class);
        doThrow(new DailyBudgetExceededException(60)).when(shared).requireAvailable(USER);
        when(shared.reserve(USER, 500, "embedding")).thenThrow(new BudgetUnavailableException());
        UsageLedger ledger = new UsageLedger(shared);

        assertThatThrownBy(() -> ledger.requireAvailable(USER)).isInstanceOf(DailyBudgetExceededException.class);
        assertThatThrownBy(() -> ledger.reserve(USER, 500, "embedding"))
                .isInstanceOf(BudgetUnavailableException.class);
    }

    @Test
    void theDisabledLedgerAccountsNothing() {
        UsageLedger ledger = new UsageLedger(DailyTokenLedger.DISABLED);

        assertThat(ledger.enabled()).isFalse();
        ledger.requireAvailable(USER);
        assertThat(ledger.reserve(USER, 10_000, "chat")).isSameAs(DailyTokenLedger.Reservation.NONE);
        ledger.settle(DailyTokenLedger.Reservation.NONE, 10_000);    // no-op, never throws
    }

    @Test
    void itRequiresALedgerAndHasNoStateOfItsOwn() {
        assertThatThrownBy(() -> new UsageLedger(null)).isInstanceOf(NullPointerException.class);

        // the only instance field is the shared ledger: no counters, no Redis template, no second budget
        Field[] fields = Arrays.stream(UsageLedger.class.getDeclaredFields())
                .filter(f -> !Modifier.isStatic(f.getModifiers()) && !f.isSynthetic())
                .toArray(Field[]::new);
        assertThat(fields).hasSize(1);
        assertThat(fields[0].getType()).isEqualTo(DailyTokenLedger.class);
    }
}
