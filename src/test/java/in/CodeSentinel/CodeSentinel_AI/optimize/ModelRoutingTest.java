package in.CodeSentinel.CodeSentinel_AI.optimize;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Part 10: {@link ModelRouter} picks only configured, allow-listed models; {@link RouterAdvisor} changes only the model. */
class ModelRoutingTest {

    private static OptimizationProperties routing(String cheap, String smart) {
        return new OptimizationProperties(true, null, null,
                new OptimizationProperties.Router(true, cheap, smart, List.of("cheap-model-a", "smart-model-b")), null);
    }

    @Test
    void withRoutingOffEveryQuestionKeepsTheConfiguredModel() {
        ModelRouter router = new ModelRouter(OptimizationProperties.disabled());
        for (String q : List.of("Where is OwnerController?", "Why does the flow fail end-to-end?")) {
            ModelRouter.ModelChoice c = router.chooseModel(q);
            assertThat(c.model()).isNull();
            assertThat(c.reason()).isEqualTo("routing-off");
        }
    }

    @Test
    void lookupsUseTheCheapModelAndReasoningKeepsTheSmartOne() {
        ModelRouter router = new ModelRouter(routing("cheap-model-a", null));
        assertThat(router.chooseModel("What does OwnerController.processFindForm return?").model())
                .isEqualTo("cheap-model-a");
        assertThat(router.chooseModel("Which annotation is on PetController?").tier())
                .isEqualTo(ModelRouter.Tier.CHEAP);
        for (String q : List.of("How does the owner search flow work?", "Why is VisitController insecure?",
                "Compare OwnerRepository and VetRepository", "Is PetValidator thread-safe?",
                "Explain A, B and C: ClassA ClassB ClassC", "Login kaise hota hai?", "x".repeat(200))) {
            ModelRouter.ModelChoice c = router.chooseModel(q);
            assertThat(c.tier()).as(q).isEqualTo(ModelRouter.Tier.SMART);
            assertThat(c.model()).as(q).isNull();             // null = the configured spring.ai.openai.chat.model
        }
        assertThat(new ModelRouter(routing("cheap-model-a", "smart-model-b"))
                .chooseModel("How does the owner search flow work?").model()).isEqualTo("smart-model-b");
    }

    private static ChatClientRequest request(ChatOptions options, String routed) {
        Map<String, Object> context = new HashMap<>();
        if (routed != null) {
            context.put(RouterAdvisor.MODEL, routed);
        }
        return ChatClientRequest.builder().prompt(new Prompt(List.of(new UserMessage("q")), options))
                .context(context).build();
    }

    @Test
    void theAdvisorReplacesOnlyTheModelAndKeepsEveryOtherOption() {
        RouterAdvisor advisor = new RouterAdvisor(routing("cheap-model-a", null));
        OpenAiChatOptions original = OpenAiChatOptions.builder().model("configured-model").maxCompletionTokens(1000)
                .replayReasoningContent(false).temperature(0.2).build();

        ChatClientRequest routed = advisor.route(request(original, "cheap-model-a"));

        OpenAiChatOptions after = (OpenAiChatOptions) routed.prompt().getOptions();
        assertThat(after.getModel()).isEqualTo("cheap-model-a");
        assertThat(after.getMaxCompletionTokens()).isEqualTo(1000);
        assertThat(after.getReplayReasoningContent()).isFalse();
        assertThat(after.getTemperature()).isEqualTo(0.2);
        assertThat(routed.prompt().getInstructions()).isEqualTo(request(original, null).prompt().getInstructions());
        assertThat(original.getModel()).isEqualTo("configured-model");   // the input is not mutated
    }

    @Test
    void theAdvisorIgnoresMissingDisallowedOrNonOpenAiRoutes() {
        OpenAiChatOptions original = OpenAiChatOptions.builder().model("configured-model").maxCompletionTokens(1000)
                .build();
        RouterAdvisor advisor = new RouterAdvisor(routing("cheap-model-a", null));

        ChatClientRequest none = request(original, null);
        assertThat(advisor.route(none)).isSameAs(none);
        ChatClientRequest notAllowed = request(original, "some-other-model");
        assertThat(advisor.route(notAllowed)).isSameAs(notAllowed);
        ChatClientRequest generic = request(ChatOptions.builder().model("configured-model").build(), "cheap-model-a");
        assertThat(advisor.route(generic)).isSameAs(generic);
        // routing switched off: even an allow-listed parameter is ignored
        ChatClientRequest off = request(original, "cheap-model-a");
        assertThat(new RouterAdvisor(OptimizationProperties.disabled()).route(off)).isSameAs(off);

        assertThat(advisor.getOrder()).isGreaterThan(in.CodeSentinel.CodeSentinel_AI.budget.BudgetAdvisor.ORDER);
    }
}
