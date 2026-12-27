package in.CodeSentinel.CodeSentinel_AI.budget;

import org.springframework.ai.chat.messages.UserMessage;
import in.CodeSentinel.CodeSentinel_AI.agent.AgentProperties;
import in.CodeSentinel.CodeSentinel_AI.agent.TokenBudget;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.function.FunctionToolCallback;

import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase D item 1: {@link BudgetAdvisor} reserves the REQUEST's own output cap when it is set and not above the
 * configured maximum (app.rag.max-completion-tokens, 2500), and the configured maximum otherwise. Real ChatClient over
 * a mocked ChatModel; no network.
 *
 * <p>Scope fact pinned here: the agent reviewer and action drafter do NOT go through BudgetAdvisor (they call
 * {@code ChatModel} directly and reserve in their own loop with their own per-call cap); only ChatClients built from
 * Spring AI's builder do: the RAG answer and the query rewriter.
 */
class BudgetAdvisorRequestCapTest {

    private static final int CONFIGURED_MAX = 2500;
    private static final long USER = 7L;

    private ChatModel chatModel;
    private RecordingLedger ledger;

    @BeforeEach
    void setUp() {
        chatModel = mock(ChatModel.class);
        modelOptions(OpenAiChatOptions.builder().model("gpt-5.4-mini").maxCompletionTokens(1000).build());
        when(chatModel.call(any(Prompt.class)))
                .thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage("ok")))));
        ledger = new RecordingLedger(600_000);
    }

    private void modelOptions(OpenAiChatOptions o) {
        when(chatModel.getOptions()).thenReturn(o);
        when(chatModel.getDefaultOptions()).thenReturn(o);
    }

    private ChatClient client(OpenAiChatOptions.Builder requestOptions) {
        ChatClient.Builder b = ChatClient.builder(chatModel).defaultAdvisors(new BudgetAdvisor(ledger, CONFIGURED_MAX));
        if (requestOptions != null) {
            b.defaultOptions(requestOptions);
        }
        return b.build();
    }

    private Prompt call(ChatClient client) {
        client.prompt().system("s").user("q").advisors(a -> a.param(BudgetAdvisor.USER_ID, USER)).call().chatResponse();
        ArgumentCaptor<Prompt> p = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(p.capture());
        return p.getValue();
    }

    private static OpenAiChatOptions.Builder cap(int maxCompletionTokens) {
        OpenAiChatOptions.Builder b = OpenAiChatOptions.builder();
        b.maxCompletionTokens(maxCompletionTokens);
        return b;
    }

    // ------------------------------------------------------------------ (c) RAG chat still reserves 2500

    @Test
    void ragChatReservesItsOwn2500() {
        Prompt sent = call(client(cap(2500)));
        assertThat(ledger.reservations.get(0).tokens())
                .isEqualTo(TokenEstimates.upperBound(sent.getInstructions(), List.of(), 2500));
    }

    @Test
    void aSmallerRequestCapReservesOnlyThatCap() {
        Prompt sent = call(client(cap(150)));                            // the query rewriter's cap
        assertThat(ledger.reservations.get(0).tokens())
                .isEqualTo(TokenEstimates.upperBound(sent.getInstructions(), List.of(), 150));
        Prompt defaults = sent;
        assertThat(((OpenAiChatOptions) defaults.getOptions()).getMaxCompletionTokens()).isEqualTo(150);
    }

    @Test
    void theModelDefaultCapIsReservedWhenTheRequestSetsNone() {
        Prompt sent = call(client(null));                                // only the model's own 1000
        assertThat(ledger.reservations.get(0).tokens())
                .isEqualTo(TokenEstimates.upperBound(sent.getInstructions(), List.of(), 1000));
    }

    @Test
    void reservedOutputRules() {
        assertThat(BudgetAdvisor.reservedOutput(OpenAiChatOptions.builder().maxCompletionTokens(150).build(), 2500))
                .isEqualTo(150);
        assertThat(BudgetAdvisor.reservedOutput(OpenAiChatOptions.builder().maxCompletionTokens(2500).build(), 2500))
                .isEqualTo(2500);
        // Spring AI's builder keeps only one of max_tokens / max_completion_tokens (the last set): the one sent counts
        OpenAiChatOptions both = OpenAiChatOptions.builder().maxTokens(300).maxCompletionTokens(200).build();
        assertThat(both.getMaxTokens()).isNull();
        assertThat(BudgetAdvisor.reservedOutput(both, 2500)).isEqualTo(200);
        assertThat(BudgetAdvisor.reservedOutput(OpenAiChatOptions.builder().maxTokens(300).build(), 2500)).isEqualTo(300);
        assertThat(BudgetAdvisor.reservedOutput(OpenAiChatOptions.builder().build(), 2500)).as("none: configured")
                .isEqualTo(2500);
        assertThat(BudgetAdvisor.reservedOutput(null, 2500)).isEqualTo(2500);
        assertThat(BudgetAdvisor.reservedOutput(ChatOptions.builder().maxTokens(400).build(), 2500)).isEqualTo(400);
        assertThat(BudgetAdvisor.reservedOutput(OpenAiChatOptions.builder().maxCompletionTokens(9000).build(), 2500))
                .as("above the maximum never gets here (refused first); if it did, the maximum").isEqualTo(2500);
    }

    // ------------------------------------------------------------------ (d) nothing refused before is now allowed

    @Test
    void aCapAboveTheConfiguredMaximumIsStillRefusedBeforeAnyReservationOrCall() {
        assertThatThrownBy(() -> call(client(cap(3000))))
                .isInstanceOf(UnaccountedRequestFeatureException.class);
        assertThat(ledger.reservations).isEmpty();
        verify(chatModel, never()).call(any(Prompt.class));
    }

    @Test
    void aRequestWithoutAnyOutputCapIsStillRefused() {
        modelOptions(OpenAiChatOptions.builder().model("gpt-5.4-mini").build());
        assertThatThrownBy(() -> call(client(null))).isInstanceOf(UnaccountedRequestFeatureException.class);
        assertThat(ledger.reservations).isEmpty();
    }

    @Test
    void severalCompletionsToolsAndStructuredOutputAreStillRefused() {
        OpenAiChatOptions.Builder n2 = cap(150);
        n2.n(2);
        assertThatThrownBy(() -> call(client(n2))).isInstanceOf(UnaccountedRequestFeatureException.class);

        OpenAiChatOptions.Builder json = cap(150);
        json.responseFormat(OpenAiChatModel.ResponseFormat.builder()
                .type(OpenAiChatModel.ResponseFormat.Type.JSON_OBJECT).build());
        assertThatThrownBy(() -> call(client(json))).isInstanceOf(UnaccountedRequestFeatureException.class);

        OpenAiChatOptions.Builder tools = cap(150);
        tools.toolCallbacks(List.of(FunctionToolCallback.builder("lookup", (Function<String, String>) s -> s)
                .description("d").inputType(String.class).build()));
        assertThatThrownBy(() -> call(client(tools))).isInstanceOf(UnaccountedRequestFeatureException.class);

        assertThat(ledger.reservations).isEmpty();
        verify(chatModel, never()).call(any(Prompt.class));
    }

    // ------------------------------------------------------------------ (a) and (b): the agents' own budget

    @Test
    void anAgentRunAtTheMinimumBudgetIsStillAdmittedAndReservesItsOwnPerCallCap() {
        AgentProperties props = AgentProperties.defaults();
        assertThat(props.maxOutputTokensPerCall()).isEqualTo(AgentProperties.DEFAULT_MAX_OUTPUT_TOKENS_PER_CALL)
                .isEqualTo(1000);

        // (a) a run with maxTokens 8000 (the minimum) still admits its first call
        TokenBudget min = TokenBudget.forRun(props, 8_000);
        assertThat(min.reserve(min.maxInputPerCall())).isPresent();
        // (b) each agent call reserves its own cap (1000), never the RAG answer's 2500
        assertThat(min.reserve(100)).get().extracting(TokenBudget.Reservation::output).isEqualTo(1000);
        assertThat(min.maxOutputPerCall()).isEqualTo(1000).isLessThan(CONFIGURED_MAX);
    }

    // ------------------------------------------------------------------ Phase H: the deep cap (approved widening)

    /** The production wiring: the configured maximum is the larger of app.rag.max- and deep-max-completion-tokens. */
    private static final int PHASE_H_MAX = BudgetConfiguration.configuredMaximum(2500, 3500);

    private ChatClient deepClient(OpenAiChatOptions.Builder requestOptions) {
        ChatClient.Builder b = ChatClient.builder(chatModel).defaultAdvisors(new BudgetAdvisor(ledger, PHASE_H_MAX));
        if (requestOptions != null) {
            b.defaultOptions(requestOptions);
        }
        return b.build();
    }

    @Test
    void theConfiguredMaximumIsTheLargerCap() {
        assertThat(PHASE_H_MAX).isEqualTo(3500);
        assertThat(BudgetConfiguration.configuredMaximum(4000, 3500)).isEqualTo(4000);
    }

    @Test
    void aDeepAnswerReservesItsFull3500() {
        Prompt sent = call(deepClient(cap(3500)));
        assertThat(ledger.reservations).hasSize(1);
        assertThat(ledger.reservations.get(0).tokens())
                .isEqualTo(TokenEstimates.upperBound(sent.getInstructions(), List.of(), 3500));
    }

    @Test
    void anOrdinaryAnswerStillReservesOnly2500UnderTheLargerMaximum() {
        Prompt sent = call(deepClient(cap(2500)));
        assertThat(ledger.reservations.get(0).tokens())
                .isEqualTo(TokenEstimates.upperBound(sent.getInstructions(), List.of(), 2500));
    }

    @Test
    void theOnlyWideningIsACapUpTo3500EverythingElseRefusedBeforeIsStillRefused() {
        // newly allowed (approved): 2501..3500, each reserved in full (see aDeepAnswerReservesItsFull3500)
        assertThatCode(() -> RequestFeatureGuard.requireAccountable("chat", List.of(new UserMessage("q")),
                OpenAiChatOptions.builder().maxCompletionTokens(3500).reasoningEffort("medium").build(), PHASE_H_MAX,
                List.of())).doesNotThrowAnyException();

        // still refused, with no model call and no reservation
        List<OpenAiChatOptions.Builder> refused = List.of(
                cap(3501),                                                                  // above the maximum
                cap(3000).n(2),                                                             // several completions
                cap(3000).responseFormat(org.springframework.ai.openai.OpenAiChatModel.ResponseFormat.builder()
                        .type(org.springframework.ai.openai.OpenAiChatModel.ResponseFormat.Type.JSON_OBJECT).build()),
                cap(3000).toolCallbacks(List.of(org.springframework.ai.tool.function.FunctionToolCallback
                        .builder("lookup", (java.util.function.Function<String, String>) s -> s).description("d")
                        .inputType(String.class).build())));                               // tools not counted
        for (OpenAiChatOptions.Builder options : refused) {
            assertThatThrownBy(() -> deepClient(options).prompt().system("s").user("q")
                    .advisors(a -> a.param(BudgetAdvisor.USER_ID, USER)).call().chatResponse())
                    .isInstanceOf(UnaccountedRequestFeatureException.class);
        }
        // no output cap at all (neither the request nor the model sets one)
        modelOptions(OpenAiChatOptions.builder().model("gpt-5.4-mini").build());
        assertThatThrownBy(() -> deepClient(null).prompt().system("s").user("q")
                .advisors(a -> a.param(BudgetAdvisor.USER_ID, USER)).call().chatResponse())
                .isInstanceOf(UnaccountedRequestFeatureException.class);

        verify(chatModel, never()).call(any(Prompt.class));
        assertThat(ledger.reservations).isEmpty();
    }
}
