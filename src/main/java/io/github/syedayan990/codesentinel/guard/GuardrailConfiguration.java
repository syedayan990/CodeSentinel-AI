package io.github.syedayan990.codesentinel.guard;

import org.springframework.ai.chat.client.ChatClientBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Adds the guard advisors to every {@code ChatClient} built from Spring AI's auto-configured
 * {@code ChatClient.Builder} (today: the RAG chat in {@code RagService}). The agent runs call
 * {@code ChatModel} directly and are guarded inside their tools, drafter and approval flow instead.
 */
@Configuration
public class GuardrailConfiguration {

    @Bean
    ChatClientBuilderCustomizer guardrailAdvisors() {
        return builder -> builder.defaultAdvisors(
                new OutputGuardAdvisor(),
                new InputGuardAdvisor()
        );
    }
}