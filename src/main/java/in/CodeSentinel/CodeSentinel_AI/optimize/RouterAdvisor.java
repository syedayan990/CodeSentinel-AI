package in.CodeSentinel.CodeSentinel_AI.optimize;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;

/**
 * Part 10: Applies the model selected by ModelRouter.
 * <p>
 * Runs after the request guards and BudgetAdvisor.
 * Changes only the model name while preserving all other
 * OpenAI chat options, including max-completion-tokens.
 * <p>
 * Routing is ignored when disabled, the selected model is
 * not allow-listed, or the request does not use OpenAI options.
 */
public final class RouterAdvisor implements CallAdvisor, StreamAdvisor {

    private static final Logger log =
            LoggerFactory.getLogger(RouterAdvisor.class);

    public static final String MODEL = "codesentinel.route.model";

    private final OptimizationProperties props;

    public RouterAdvisor(OptimizationProperties props) {
        this.props = props;
    }

    @Override
    public String getName() {
        return "CodeSentinelRouter";
    }

    @Override
    public int getOrder() {
        // Run after guards and BudgetAdvisor, immediately before the model call.
        return Ordered.HIGHEST_PRECEDENCE + 400;
    }

    @Override
    public ChatClientResponse adviseCall(
            ChatClientRequest request,
            CallAdvisorChain chain
    ) {
        return chain.nextCall(route(request));
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(
            ChatClientRequest request,
            StreamAdvisorChain chain
    ) {
        return chain.nextStream(route(request));
    }

    /**
     * Changes only the model for an explicitly selected,
     * allow-listed OpenAI model.
     */
    ChatClientRequest route(ChatClientRequest request) {

        Object selected = request.context().get(MODEL);

        if (!(selected instanceof String model) || model.isBlank()) {
            return request;
        }

        // Fail safely if routing is disabled or model is not allow-listed.
        if (!props.modelRoutingOn()
                || !props.router().allowedModels().contains(model)) {

            log.warn(
                    "Model route ignored: routing is off or the model is not in app.optimization.router.allowed-models"
            );

            return request;
        }

        ChatOptions current = request.prompt().getOptions();

        // Never replace OpenAI options with generic ChatOptions.
        if (!(current instanceof OpenAiChatOptions openAiOptions)) {

            log.warn(
                    "Model route ignored: request options are not OpenAI chat options"
            );

            return request;
        }

        // Preserve every existing option; change only the model.
        OpenAiChatOptions routedOptions = openAiOptions
                .mutate()
                .model(model)
                .build();

        return request.mutate()
                .prompt(
                        request.prompt()
                                .mutate()
                                .chatOptions(routedOptions)
                                .build()
                )
                .build();
    }
}