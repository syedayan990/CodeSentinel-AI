package in.CodeSentinel.CodeSentinel_AI.budget;

import org.springframework.ai.chat.client.ChatClientBuilderCustomizer;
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

    /** The reservation's output allowance is the configured completion limit of the chat model. */
    @Bean
    ChatClientBuilderCustomizer budgetAdvisor(DailyTokenLedger ledger,
                                              @Value("${spring.ai.openai.chat.max-completion-tokens:1000}") int maxOut) {
        return builder -> builder.defaultAdvisors(new BudgetAdvisor(ledger, maxOut));
    }
}
