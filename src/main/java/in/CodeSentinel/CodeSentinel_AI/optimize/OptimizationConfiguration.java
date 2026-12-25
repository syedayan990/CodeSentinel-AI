package in.CodeSentinel.CodeSentinel_AI.optimize;

import org.springframework.ai.chat.client.ChatClientBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Part 10: adds {@link RouterAdvisor} to the ChatClient built from Spring AI's auto-configured builder (the RAG chat).
 * It is inert without its advisor parameter. Nothing budget-related is registered here: the daily token budget stays
 * {@code BudgetConfiguration} / {@code BudgetAdvisor} / {@code RedisDailyTokenLedger}.
 */
@Configuration
public class OptimizationConfiguration {

    @Bean
    ChatClientBuilderCustomizer routerAdvisor(OptimizationProperties props) {
        return builder -> builder.defaultAdvisors(new RouterAdvisor(props));
    }
}
