package in.CodeSentinel.CodeSentinel_AI.optimize;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import reactor.core.publisher.Flux;

import java.util.Objects;

/**
 * Per-user daily token budget at the model boundary of the RAG chat (Part 10), as seen from the optimize package.
 *
 * <p>All enforcement is the budget package's {@link in.CodeSentinel.CodeSentinel_AI.budget.BudgetAdvisor}: this
 * class only delegates to it, over the same shared ledger ({@link UsageLedger#ledger()}). So the budget's rules hold
 * unchanged: the request is checked by {@code RequestFeatureGuard}, an upper-bound reservation is made BEFORE the
 * call, settled once afterwards, a request without {@link #USER_ID} is refused while the budget is on, and an
 * unreachable store refuses the call (503).
 *
 * <p>Not registered by default: {@code budget.BudgetConfiguration} already adds the budget advisor to the RAG
 * ChatClient. Registering this one on the same client as well would reserve twice for one call.
 */
public final class BudgetAdvisor implements CallAdvisor, StreamAdvisor {

    /** The same advisor parameter as the budget package's advisor. */
    public static final String USER_ID = in.CodeSentinel.CodeSentinel_AI.budget.BudgetAdvisor.USER_ID;

    private final in.CodeSentinel.CodeSentinel_AI.budget.BudgetAdvisor delegate;

    /**
     * @param ledger          the shared ledger (never a separate one)
     * @param maxOutputTokens the completion limit the reservation allows for (the chat model's max-completion-tokens)
     */
    public BudgetAdvisor(UsageLedger ledger, int maxOutputTokens) {
        Objects.requireNonNull(ledger, "ledger");
        this.delegate = new in.CodeSentinel.CodeSentinel_AI.budget.BudgetAdvisor(ledger.ledger(), maxOutputTokens);
    }

    @Override
    public String getName() {
        return delegate.getName();
    }

    @Override
    public int getOrder() {
        // inside the guards (blocked questions cost nothing), before the router and the model
        return delegate.getOrder();
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        return delegate.adviseCall(request, chain);
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        return delegate.adviseStream(request, chain);
    }
}
