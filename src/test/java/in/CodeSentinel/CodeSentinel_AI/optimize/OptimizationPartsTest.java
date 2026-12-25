package in.CodeSentinel.CodeSentinel_AI.optimize;

import in.CodeSentinel.CodeSentinel_AI.budget.DailyTokenLedger;
import in.CodeSentinel.CodeSentinel_AI.common.RateLimitExceededException;
import in.CodeSentinel.CodeSentinel_AI.rag.api.ChatAnswer;
import in.CodeSentinel.CodeSentinel_AI.repos.Repo;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.http.HttpStatus;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Part 10: the optimize-package wrappers ({@link CacheAdvisor}, {@link BudgetAdvisor},
 * {@link DailyBudgetExceededException}) are views of the existing implementations, never second ones: the cache is
 * {@link AnswerCache} with all its safeguards, the budget is the budget package's advisor over the shared ledger.
 */
class OptimizationPartsTest {

    private static final long USER = 7L;

    private static List<Field> instanceFields(Class<?> type) {
        return Arrays.stream(type.getDeclaredFields())
                .filter(f -> !Modifier.isStatic(f.getModifiers()) && !f.isSynthetic())
                .toList();
    }

    // ------------------------------------------------------------------ CacheAdvisor -> AnswerCache

    @Test
    void cacheAdvisorDelegatesEveryOperationToAnswerCache() {
        AnswerCache cache = mock(AnswerCache.class);
        Repo repo = mock(Repo.class);
        float[] vector = new float[1536];
        ChatAnswer answer = new ChatAnswer("a [1]", true, true, List.of(), true, "m", null, null, 1);
        AnswerCache.Hit hit = new AnswerCache.Hit(
                new AnswerCache.CachedAnswer("a [1]", true, true, List.of(), "m"), ChatAnswer.BY_CACHE);
        when(cache.exact(repo, "Where is OwnerController?")).thenReturn(Optional.of(hit));
        when(cache.semantic(USER, repo, "Where is OwnerController?", vector)).thenReturn(Optional.empty());
        CacheAdvisor advisor = new CacheAdvisor(cache);

        assertThat(advisor.exact(repo, "Where is OwnerController?")).containsSame(hit);
        assertThat(advisor.semantic(USER, repo, "Where is OwnerController?", vector)).isEmpty();
        advisor.store(repo, "Where is OwnerController?", vector, answer);

        verify(cache).exact(repo, "Where is OwnerController?");
        verify(cache).semantic(USER, repo, "Where is OwnerController?", vector);
        verify(cache).store(repo, "Where is OwnerController?", vector, answer);
        verifyNoMoreInteractions(cache);
        verifyNoInteractions(repo);              // no key, SHA or owner logic of its own
    }

    @Test
    void cacheAdvisorHasNoCacheOfItsOwn() {
        assertThatThrownBy(() -> new CacheAdvisor(null)).isInstanceOf(NullPointerException.class);
        List<Field> fields = instanceFields(CacheAdvisor.class);
        assertThat(fields).hasSize(1);
        assertThat(fields.get(0).getType()).isEqualTo(AnswerCache.class);
    }

    // ------------------------------------------------------------------ BudgetAdvisor -> budget.BudgetAdvisor

    @Test
    void budgetAdvisorIsTheBudgetPackagesAdvisor() {
        BudgetAdvisor advisor = new BudgetAdvisor(new UsageLedger(DailyTokenLedger.DISABLED), 1000);

        assertThat(BudgetAdvisor.USER_ID).isEqualTo(in.CodeSentinel.CodeSentinel_AI.budget.BudgetAdvisor.USER_ID);
        assertThat(advisor.getOrder()).isEqualTo(in.CodeSentinel.CodeSentinel_AI.budget.BudgetAdvisor.ORDER);
        assertThat(advisor.getName()).isEqualTo("CodeSentinelBudget");
        // budget (reservation) runs before the router, which runs immediately before the model
        assertThat(advisor.getOrder())
                .isLessThan(new RouterAdvisor(OptimizationProperties.disabled()).getOrder());
        assertThatThrownBy(() -> new BudgetAdvisor(null, 1000)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new BudgetAdvisor(new UsageLedger(DailyTokenLedger.DISABLED), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void withTheBudgetOnARequestWithoutAnOwnerIsRefusedBeforeAnyReservationOrModelCall() {
        DailyTokenLedger shared = mock(DailyTokenLedger.class);
        when(shared.enabled()).thenReturn(true);
        CallAdvisorChain chain = mock(CallAdvisorChain.class);
        BudgetAdvisor advisor = new BudgetAdvisor(new UsageLedger(shared), 1000);
        ChatClientRequest noOwner = ChatClientRequest.builder()
                .prompt(new Prompt(List.of(new UserMessage("q")))).context(new HashMap<>()).build();

        assertThatThrownBy(() -> advisor.adviseCall(noOwner, chain)).isInstanceOf(IllegalStateException.class);
        verify(shared, never()).reserve(anyLong(), anyLong(), anyString());
        verify(chain, never()).nextCall(any());
    }

    @Test
    void withTheBudgetOffTheRequestPassesThroughUnchargedAndUnchanged() {
        CallAdvisorChain chain = mock(CallAdvisorChain.class);
        ChatClientRequest request = ChatClientRequest.builder()
                .prompt(new Prompt(List.of(new UserMessage("q")))).context(new HashMap<>()).build();

        new BudgetAdvisor(new UsageLedger(DailyTokenLedger.DISABLED), 1000).adviseCall(request, chain);

        verify(chain).nextCall(request);
    }

    // ------------------------------------------------------------------ DailyBudgetExceededException

    @Test
    void theOptimizeBudgetExceptionIsTheBudgetPackagesException() {
        DailyBudgetExceededException e = new DailyBudgetExceededException(0);

        assertThat(e).isInstanceOf(in.CodeSentinel.CodeSentinel_AI.budget.DailyBudgetExceededException.class)
                .isInstanceOf(RateLimitExceededException.class);
        assertThat(DailyBudgetExceededException.CODE).isEqualTo("DAILY_TOKEN_BUDGET_EXCEEDED");
        assertThat(e.getCode()).isEqualTo(DailyBudgetExceededException.CODE);
        assertThat(e.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(e.getRetryAfterSeconds()).isEqualTo(1);              // at least 1 second (Retry-After)
        assertThat(e.getMessage())
                .isEqualTo(in.CodeSentinel.CodeSentinel_AI.budget.DailyBudgetExceededException.MESSAGE);
    }
}
