package in.CodeSentinel.CodeSentinel_AI.budget;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Part 10 Stage E.2: what the REAL Spring AI 2.1 {@link OpenAiChatModel} serializes, captured by an in-process
 * loopback HTTP stub (no network, no API key, no cost). Proves the facts {@link RequestFeatureGuard} relies on:
 * reasoning from a provider reply is replayed as {@code reasoning_content} unless {@code replayReasoningContent} is
 * FALSE (the agents' setting), and ChatClient's merged model defaults are what the budget advisor checks and what
 * is sent.
 */
class RequestSerializationTest {

    private static final String SECRET = "private-reasoning-never-counted";
    private static final String REPLY = """
            {"id":"chatcmpl-1","object":"chat.completion","created":1766000000,"model":"gpt-5.4-mini",
             "choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","content":null,
               "reasoning_content":"%s",
               "tool_calls":[{"id":"call_1","type":"function","function":{"name":"readFile","arguments":"{\\"path\\":\\"src/A.java\\"}"}}]}}],
             "usage":{"prompt_tokens":40,"completion_tokens":8,"total_tokens":48}}
            """.formatted(SECRET);

    private static final String TEXT_REPLY = """
            {"id":"chatcmpl-2","object":"chat.completion","created":1766000000,"model":"gpt-5.4-mini",
             "choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"PetValidator [1]."}}],
             "usage":{"prompt_tokens":40,"completion_tokens":8,"total_tokens":48}}
            """;

    private final JsonMapper json = JsonMapper.builder().build();
    private volatile String reply = REPLY;
    private final List<String> bodies = Collections.synchronizedList(new ArrayList<>());
    private HttpServer stub;

    @BeforeEach
    void startStub() throws IOException {
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.createContext("/", ex -> {
            try (ex) {
                bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] out = reply.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
            }
        });
        stub.start();
    }

    @AfterEach
    void stopStub() {
        stub.stop(0);
    }

    private OpenAiChatModel model(OpenAiChatOptions.Builder defaults) {
        return OpenAiChatModel.builder().options(defaults
                .baseUrl("http://127.0.0.1:" + stub.getAddress().getPort())
                .apiKey("test-not-a-real-key").maxRetries(0).build()).build();
    }

    private static final ToolCallback READ_FILE = FunctionToolCallback.builder("readFile",
            (Function<String, String>) s -> s).description("Reads a file").inputType(String.class).build();

    /** Exactly what the agents build (AgentReviewer / AgentActionDrafter), with or without the replay switch. */
    private static OpenAiChatOptions agentOptions(Boolean replay) {
        return OpenAiChatOptions.builder().model("gpt-5.4-mini").maxCompletionTokens(1000).replayReasoningContent(replay)
                .toolCallbacks(List.of(READ_FILE)).parallelToolCalls(false).build();
    }

    private static List<Message> replayOf(AssistantMessage reply) {
        return List.of(new SystemMessage("You review code."), new UserMessage("Review PR #3"), reply,
                ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("call_1",
                        "readFile", "class A {}"))).build());
    }

    private JsonNode body(int i) {
        return json.readTree(bodies.get(i));
    }

    @Test
    void providerReasoningIsKeptOnTheReplyAndNeverResentWithTheAgentsReplaySetting() {
        OpenAiChatModel model = model(OpenAiChatOptions.builder());
        ChatResponse first = model.call(new Prompt(List.of(new UserMessage("Review PR #3")), agentOptions(false)));
        AssistantMessage reply = first.getResult().getOutput();
        // Spring AI kept the provider's reasoning on the reply, so the agents' next request would carry it...
        assertThat(!reply.getReasoning().isEmpty() || SECRET.equals(reply.getMetadata().get("reasoningContent")))
                .as("reasoning parsed from the reply").isTrue();
        assertThat(reply.getToolCalls()).hasSize(1);

        // ...but with replayReasoningContent=FALSE it is not serialized, and the request is accountable
        List<Message> next = replayOf(reply);
        RequestFeatureGuard.requireAccountable("agent-review", next, agentOptions(false), 1000, List.of(READ_FILE));
        model.call(new Prompt(next, agentOptions(false)));
        assertThat(bodies.get(1)).doesNotContain("reasoning_content").doesNotContain(SECRET);

        // with the Spring AI default (null) the same reply IS replayed: exactly what the guard refuses
        model.call(new Prompt(next, agentOptions(null)));
        assertThat(bodies.get(2)).contains("reasoning_content").contains(SECRET);
        assertThatThrownBy(() -> RequestFeatureGuard.requireAccountable("agent-review", next, agentOptions(null), 1000,
                List.of(READ_FILE))).isInstanceOf(UnaccountedRequestFeatureException.class);
    }

    @Test
    void aReasoningPartIsSerializedOnlyWhenReplayIsNotFalse() {
        OpenAiChatModel model = model(OpenAiChatOptions.builder());
        AssistantMessage reply = AssistantMessage.builder().content("").reasoning(ReasoningPart.of(SECRET))
                .toolCalls(List.of(new AssistantMessage.ToolCall("call_1", "function", "readFile",
                        "{\"path\":\"src/A.java\"}"))).build();

        model.call(new Prompt(replayOf(reply), agentOptions(false)));
        model.call(new Prompt(replayOf(reply), agentOptions(null)));

        assertThat(bodies.get(0)).doesNotContain(SECRET);
        assertThat(bodies.get(1)).contains(SECRET);
        // the fields the agents' accepted request carries are exactly the ones the estimator counts
        JsonNode sent = body(0);
        List<String> fields = new ArrayList<>();
        sent.properties().forEach(e -> fields.add(e.getKey()));
        assertThat(fields).containsExactlyInAnyOrder("messages", "model", "max_completion_tokens", "tools",
                "parallel_tool_calls");
        assertThat(sent.get("max_completion_tokens").asInt()).isEqualTo(1000);
    }

    @Test
    void chatClientMergesTheModelDefaultsAndTheAdvisorRefusesBillableOnesBeforeAnyHttpRequest() {
        reply = TEXT_REPLY;                 // no tool call, so ChatClient's tool loop has nothing to run
        RecordingLedger ledger = new RecordingLedger(100_000);

        // the real model with a billable default (n=2): refused, nothing reaches the provider
        ChatClient.Builder risky = ChatClient.builder(model(OpenAiChatOptions.builder().model("gpt-5.4-mini")
                .maxCompletionTokens(1000).n(2)));
        new BudgetConfiguration().budgetAdvisor(ledger, 1000).customize(risky);
        assertThatThrownBy(() -> risky.build().prompt().system("s").user("Where is PetValidator?")
                .advisors(a -> a.param(BudgetAdvisor.USER_ID, 7L)).call().chatResponse())
                .isInstanceOfSatisfying(UnaccountedRequestFeatureException.class,
                        e -> assertThat(e.features()).containsExactly("n=2"));
        assertThat(bodies).isEmpty();
        assertThat(ledger.reservations).isEmpty();

        // the configured defaults (model + max-completion-tokens 1000) go through, and are what is sent
        ChatClient.Builder plain = ChatClient.builder(model(OpenAiChatOptions.builder().model("gpt-5.4-mini")
                .maxCompletionTokens(1000)));
        new BudgetConfiguration().budgetAdvisor(ledger, 1000).customize(plain);
        plain.build().prompt().system("s").user("Where is PetValidator?")
                .advisors(a -> a.param(BudgetAdvisor.USER_ID, 7L)).call().chatResponse();
        assertThat(bodies).hasSize(1);
        assertThat(body(0).get("max_completion_tokens").asInt()).isEqualTo(1000);
        assertThat(body(0).has("n")).isFalse();
        assertThat(ledger.reservations).hasSize(1);
        assertThat(ledger.allSettledOnce()).isTrue();
    }
}
