package in.CodeSentinel.CodeSentinel_AI.budget;

import in.CodeSentinel.CodeSentinel_AI.observability.CodeSentinelMetrics;
import org.springframework.ai.chat.client.ChatClientBuilderCustomizer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Wires the daily token budget (Part 10 Stage 2): one shared {@link DailyTokenLedger} (Redis, or disabled with
 * {@code app.budget.enabled=false}) and the {@link BudgetAdvisor} on every ChatClient built from Spring AI's
 * auto-configured builder (today: the RAG chat). The agent review and action-drafting calls use ChatModel
 * directly and reserve through the same ledger in their own call loops.
 */
@Configuration
public class BudgetConfiguration {

    @Bean
    DailyTokenLedger dailyTokenLedger(BudgetProperties props, StringRedisTemplate redis) {
        return props.enabled() ? new RedisDailyTokenLedger(redis, props) : DailyTokenLedger.DISABLED;
    }

    /** Part 12: the advisor also records settled tokens / cost; no-op when built outside Spring (unit tests). */
    private CodeSentinelMetrics metrics = CodeSentinelMetrics.NOOP;

    @Autowired(required = false)
    void setMetrics(CodeSentinelMetrics metrics) {
        if (metrics != null) {
            this.metrics = metrics;
        }
    }

    /**
     * The reservation's output allowance is the RAG answer's output cap ({@code app.rag.max-completion-tokens},
     * answer-policy fix issue 7), which RagService sends as {@code max_completion_tokens} on every chat request.
     * RequestFeatureGuard refuses any request whose cap is above this value, so the two cannot drift apart.
     */
    @Bean
    ChatClientBuilderCustomizer budgetAdvisor(DailyTokenLedger ledger,
                                              @Value("${app.rag.max-completion-tokens:2500}") int maxOut,
                                              @Value("${app.rag.deep-max-completion-tokens:3500}") int deepMaxOut) {
        return builder -> builder.defaultAdvisors(new BudgetAdvisor(ledger, configuredMaximum(maxOut, deepMaxOut),
                metrics));
    }

    /** One maximum for both caps (tests and callers that predate the deep cap). Not a bean method. */
    ChatClientBuilderCustomizer budgetAdvisor(DailyTokenLedger ledger, int maxOut) {
        return builder -> builder.defaultAdvisors(new BudgetAdvisor(ledger, maxOut, metrics));
    }

    /**
     * Phase H: the configured maximum is the larger of the two RAG answer caps (OVERVIEW, FLOW and WHY answers may
     * ask for the deep cap). BudgetAdvisor still reserves each request's OWN cap, so an ordinary answer keeps
     * reserving 2500; RequestFeatureGuard refuses anything above this maximum.
     */
    static int configuredMaximum(int maxOut, int deepMaxOut) {
        return Math.max(maxOut, deepMaxOut);
    }
}
