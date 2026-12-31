package io.github.syedayan990.codesentinel.budget;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.content.Media;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.util.MimeType;
import org.springframework.util.MimeTypeUtils;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link RequestFeatureGuard} refuses every billable request feature the daily reservation does not
 * count, and accepts the supported text and tool-calling requests. Pure unit test; no network.
 */
class RequestFeatureGuardTest {

    private static final String SECRET = "private reasoning the budget never counted";

    private static ToolCallback tool(String name) {
        return FunctionToolCallback.builder(name, (Function<String, String>) s -> s).description("d")
                .inputType(String.class).build();
    }

    private static final List<ToolCallback> TOOLS = List.of(tool("readFile"), tool("getPrDiff"));

    /** What the agents send: model, output cap, reasoning replay OFF, the counted tool callbacks. */
    private static OpenAiChatOptions.Builder agentOptions() {
        return OpenAiChatOptions.builder().model("gpt-5.4-mini").maxCompletionTokens(1000)
                .replayReasoningContent(false).toolCallbacks(TOOLS).parallelToolCalls(false);
    }

    private static AssistantMessage toolCallReply() {
        return AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function",
                "readFile", "{\"path\":\"src/A.java\"}"))).build();
    }

    private static List<Message> conversation(AssistantMessage reply) {
        return List.of(new SystemMessage("You review code."), new UserMessage("Review PR #3"), reply,
                ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("c1", "readFile",
                        "class A {}"))).build());
    }

    private static List<String> refusal(List<Message> messages, ChatOptions options, List<ToolCallback> counted) {
        try {
            RequestFeatureGuard.requireAccountable("test", messages, options, 1000, counted);
            return List.of();
        } catch (UnaccountedRequestFeatureException e) {
            assertThat(e).isInstanceOf(BudgetUnavailableException.class);
            assertThat(e.getStatus().value()).isEqualTo(503);
            assertThat(e.getCode()).isEqualTo(BudgetUnavailableException.CODE);
            assertThat(e.getMessage()).isEqualTo(BudgetUnavailableException.MESSAGE);
            assertThat(e.path()).isEqualTo("test");
            return e.features();
        }
    }

    @Test
    void theSupportedTextAndToolCallingRequestsAreAccepted() {
        // RAG: system + user text, the merged defaults (model, output cap), no tools
        assertThat(refusal(List.of(new SystemMessage("s"), new UserMessage("q")),
                OpenAiChatOptions.builder().model("gpt-5.4-mini").maxCompletionTokens(1000).build(), List.of())).isEmpty();
        // agents: tool calls and tool responses, counted tools, replay off
        assertThat(refusal(conversation(toolCallReply()), agentOptions().build(), TOOLS)).isEmpty();
        // explicitly harmless values: one completion, a plain-text response format, text modality, a lower cap
        assertThat(refusal(conversation(toolCallReply()), agentOptions().n(1).maxCompletionTokens(500)
                .responseFormat(OpenAiChatModel.ResponseFormat.builder().type(OpenAiChatModel.ResponseFormat.Type.TEXT)
                        .build()).outputModalities(List.of("text")).build(), TOOLS)).isEmpty();
        assertThatCode(() -> RequestFeatureGuard.requireAccountableDefaults("test", null)).doesNotThrowAnyException();
        assertThatCode(() -> RequestFeatureGuard.requireAccountableDefaults("test",
                OpenAiChatOptions.builder().model("gpt-5.4-mini").maxCompletionTokens(1000).build()))
                .doesNotThrowAnyException();
    }

    @Test
    void reasoningEffortIsAllowedAndTheRagAnswerCapIsAcceptedWhenReserved() {
        // reasoning_effort is not billable content (reasoning tokens are completion
        // tokens and are capped by max_completion_tokens, which the reservation counts)
        for (String effort : List.of("minimal", "low", "medium", "high")) {
            assertThat(refusal(List.of(new SystemMessage("s"), new UserMessage("q")),
                    OpenAiChatOptions.builder().model("gpt-5.4-mini").maxCompletionTokens(1000)
                            .reasoningEffort(effort).build(), List.of())).as(effort).isEmpty();
        }
        assertThatCode(() -> RequestFeatureGuard.requireAccountable("chat",
                List.of(new SystemMessage("s"), new UserMessage("q")),
                OpenAiChatOptions.builder().model("gpt-5.4-mini").maxCompletionTokens(2500).reasoningEffort("low").build(),
                2500, List.of())).doesNotThrowAnyException();
        // everything refused before is still refused alongside it
        assertThat(refusal(conversation(toolCallReply()), agentOptions().n(2).reasoningEffort("low").build(), TOOLS))
                .containsExactly("n=2");
        assertThat(refusal(List.of(new SystemMessage("s"), new UserMessage("q")),
                OpenAiChatOptions.builder().maxCompletionTokens(2500).reasoningEffort("low").build(), List.of()))
                .as("a cap above the reservation (1000 here) is still refused")
                .containsExactly("output limit 2500 > reserved 1000");
    }

    @Test
    void severalCompletionsAreRefused() {
        assertThat(refusal(conversation(toolCallReply()), agentOptions().n(2).build(), TOOLS)).containsExactly("n=2");
    }

    @Test
    void responseFormatsAndStructuredOutputSchemasAreRefused() {
        assertThat(refusal(List.of(new UserMessage("q")), OpenAiChatOptions.builder().maxCompletionTokens(1000)
                .responseFormat(OpenAiChatModel.ResponseFormat.builder()
                        .type(OpenAiChatModel.ResponseFormat.Type.JSON_SCHEMA).jsonSchema("{\"type\":\"object\"}").build())
                .build(), List.of())).contains("response_format=JSON_SCHEMA");   // its schema is also outputSchema
        assertThat(refusal(List.of(new UserMessage("q")), OpenAiChatOptions.builder().maxCompletionTokens(1000)
                .responseFormat(OpenAiChatModel.ResponseFormat.builder()
                        .type(OpenAiChatModel.ResponseFormat.Type.JSON_OBJECT).build()).build(), List.of()))
                .containsExactly("response_format=JSON_OBJECT");
        assertThat(refusal(List.of(new UserMessage("q")), OpenAiChatOptions.builder().maxCompletionTokens(1000)
                .outputSchema("{\"type\":\"object\"}").build(), List.of())).contains("output_schema");
    }

    @Test
    void anExtraRequestBodyAudioAndNonTextModalitiesAreRefused() {
        assertThat(refusal(List.of(new UserMessage("q")), OpenAiChatOptions.builder().maxCompletionTokens(1000)
                .extraBody(Map.of("prediction", Map.of("type", "content"))).build(), List.of()))
                .containsExactly("extra_body");
        assertThat(refusal(List.of(new UserMessage("q")), OpenAiChatOptions.builder().maxCompletionTokens(1000)
                .outputModalities(List.of("text", "audio")).build(), List.of()))
                .containsExactly("modalities=[text, audio]");
    }

    @Test
    void aMissingOrLargerOutputCapThanReservedIsRefused() {
        assertThat(refusal(List.of(new UserMessage("q")), OpenAiChatOptions.builder().build(), List.of()))
                .containsExactly("no output token limit");
        assertThat(refusal(List.of(new UserMessage("q")), OpenAiChatOptions.builder().maxCompletionTokens(4000).build(),
                List.of())).containsExactly("output limit 4000 > reserved 1000");
        // the legacy max_tokens cap is held to the same limit (Spring AI keeps only one of the two caps)
        assertThat(refusal(List.of(new UserMessage("q")), OpenAiChatOptions.builder().maxTokens(2000).build(),
                List.of())).containsExactly("output limit 2000 > reserved 1000");
        assertThat(refusal(List.of(new UserMessage("q")), OpenAiChatOptions.builder().maxTokens(800).build(),
                List.of())).isEmpty();
        assertThat(refusal(List.of(new UserMessage("q")), null, List.of())).containsExactly("no request options");
        // a non-OpenAI options object is held to its generic output cap
        assertThat(refusal(List.of(new UserMessage("q")), ChatOptions.builder().build(), List.of()))
                .containsExactly("no output token limit");
        assertThat(refusal(List.of(new UserMessage("q")), ChatOptions.builder().maxTokens(1000).build(), List.of()))
                .isEmpty();
    }

    @Test
    void toolsThatTheReservationDidNotCountAreRefused() {
        // ChatClient path: nothing counted, so any tool is refused (its loop could call the model several times)
        assertThat(refusal(List.of(new UserMessage("q")), OpenAiChatOptions.builder().maxCompletionTokens(1000)
                .toolCallbacks(List.of(tool("readFile"))).build(), List.of()))
                .containsExactly("tools not counted [readFile]");
        // agents: a tool sent but not counted
        assertThat(refusal(conversation(toolCallReply()), agentOptions().build(), List.of(tool("readFile"))))
                .containsExactly("tools not counted [getPrDiff]");
    }

    @Test
    void billableModelDefaultsAreRefusedOnTheirOwn() {
        assertThatThrownBy(() -> RequestFeatureGuard.requireAccountableDefaults("agent-review",
                OpenAiChatOptions.builder().n(3).extraBody(Map.of("x", 1)).build()))
                .isInstanceOfSatisfying(UnaccountedRequestFeatureException.class, e -> {
                    assertThat(e.features()).containsExactly("default n=3", "default extra_body");
                    assertThat(e.path()).isEqualTo("agent-review");
                });
        assertThatThrownBy(() -> RequestFeatureGuard.requireAccountableDefaults("agent-review",
                OpenAiChatOptions.builder().toolCallbacks(List.of(tool("readFile"))).build()))
                .isInstanceOfSatisfying(UnaccountedRequestFeatureException.class,
                        e -> assertThat(e.features()).containsExactly("default tool callbacks"));
    }

    @Test
    void mediaInAUserMessageIsRefused() {
        UserMessage image = UserMessage.builder().text("what is in this picture?")
                .media(new Media(MimeTypeUtils.IMAGE_PNG, URI.create("https://example.invalid/a.png"))).build();
        assertThat(refusal(List.of(new SystemMessage("s"), image), OpenAiChatOptions.builder().maxCompletionTokens(1000)
                .build(), List.of())).containsExactly("messages[1].media");
    }

    private static Media image(MimeType type) {
        return Media.builder().mimeType(type).data(new byte[] {1, 2, 3}).build();
    }

    private static List<String> imageReadRefusal(List<Media> media, OpenAiChatOptions options) {
        try {
            RequestFeatureGuard.requireAccountableImageRead(List.of(new SystemMessage("s"),
                    UserMessage.builder().text("Read this image.").media(media).build()), options, 1000);
            return List.of();
        } catch (UnaccountedRequestFeatureException e) {
            assertThat(e.path()).isEqualTo(RequestFeatureGuard.IMAGE_READ_PATH);
            return e.features();
        }
    }

    @Test
    void theImageReadPathAcceptsOnePngOrJpegSentAsBytesAndNothingMore() {
        OpenAiChatOptions options = OpenAiChatOptions.builder().model("gpt-5.4-mini").maxCompletionTokens(1000).build();
        assertThat(imageReadRefusal(List.of(image(MimeTypeUtils.IMAGE_PNG)), options)).isEmpty();
        assertThat(imageReadRefusal(List.of(image(MimeTypeUtils.IMAGE_JPEG)), options)).isEmpty();
        assertThat(imageReadRefusal(List.of(image(MimeTypeUtils.IMAGE_PNG), image(MimeTypeUtils.IMAGE_JPEG)), options))
                .containsExactly("images=2 > allowed 1");
        assertThat(imageReadRefusal(List.of(image(MimeTypeUtils.IMAGE_GIF)), options))
                .containsExactly("messages[1].media type=image/gif");
        // a URL would be fetched by the provider: only bytes are accepted
        Media url = new Media(MimeTypeUtils.IMAGE_PNG, URI.create("https://example.invalid/a.png"));
        assertThat(imageReadRefusal(List.of(url), options)).containsExactly("messages[1].media type=image/png");
    }

    @Test
    void theImageReadPathKeepsEveryOtherCheck() {
        List<Media> png = List.of(image(MimeTypeUtils.IMAGE_PNG));
        assertThat(imageReadRefusal(png, OpenAiChatOptions.builder().maxCompletionTokens(1000).n(2)
                .responseFormat(OpenAiChatModel.ResponseFormat.builder()
                        .type(OpenAiChatModel.ResponseFormat.Type.JSON_OBJECT).build()).build()))
                .containsExactly("n=2", "response_format=JSON_OBJECT");
        assertThat(imageReadRefusal(png, OpenAiChatOptions.builder().build())).containsExactly("no output token limit");
        assertThat(imageReadRefusal(png, OpenAiChatOptions.builder().maxCompletionTokens(1000)
                .toolCallbacks(TOOLS).build())).containsExactly("tools not counted [readFile, getPrDiff]");
    }

    @Test
    void everyOtherPathStillRefusesTheImage() {
        UserMessage message = UserMessage.builder().text("Read this image.")
                .media(image(MimeTypeUtils.IMAGE_PNG)).build();
        for (String path : List.of("chat", "chat-stream", "agent-review", "action-draft")) {
            assertThatThrownBy(() -> RequestFeatureGuard.requireAccountable(path, List.of(message),
                    agentOptions().build(), 1000, TOOLS))
                    .isInstanceOfSatisfying(UnaccountedRequestFeatureException.class,
                            e -> assertThat(e.features()).containsExactly("messages[0].media"));
        }
    }

    @Test
    void reasoningIsRefusedUnlessReplayIsExplicitlyOff() {
        AssistantMessage partReasoning = AssistantMessage.builder().content("").reasoning(ReasoningPart.of(SECRET))
                .toolCalls(toolCallReply().getToolCalls()).build();
        AssistantMessage metadataReasoning = AssistantMessage.builder().content("")
                .properties(Map.of("reasoningContent", SECRET)).toolCalls(toolCallReply().getToolCalls()).build();
        for (AssistantMessage reply : List.of(partReasoning, metadataReasoning)) {
            // Spring AI 2.1 replays unless replayReasoningContent is FALSE: null (the default) and TRUE are refused
            assertThat(refusal(conversation(reply), agentOptions().replayReasoningContent(null).build(), TOOLS))
                    .containsExactly("messages[2].reasoning_content (replayReasoningContent is not false)");
            assertThat(refusal(conversation(reply), agentOptions().replayReasoningContent(true).build(), TOOLS))
                    .hasSize(1);
            assertThat(refusal(conversation(reply), agentOptions().build(), TOOLS)).isEmpty();   // FALSE: not sent
        }
    }

    @Test
    void extraToolCallPropertiesFromAProviderReplyAreRefused() {
        AssistantMessage metadata = AssistantMessage.builder().content("")
                .properties(Map.of(RequestFeatureGuard.TOOL_CALL_PROPERTIES_METADATA, Map.of("c1", "{\"sig\":\"x\"}")))
                .toolCalls(toolCallReply().getToolCalls()).build();
        AssistantMessage payload = AssistantMessage.builder().content("").part(new ToolCallPart(
                toolCallReply().getToolCalls().get(0), new OpaquePayload(OpenAiChatModel.CHAT_COMPLETIONS_PROVIDER,
                OpenAiChatModel.PAYLOAD_TOOL_CALL_ADDITIONAL_PROPERTIES, "{\"sig\":\"x\"}"), Map.of())).build();
        assertThat(refusal(conversation(metadata), agentOptions().build(), TOOLS))
                .containsExactly("messages[2].tool_calls additional properties");
        assertThat(refusal(conversation(payload), agentOptions().build(), TOOLS))
                .containsExactly("messages[2].tool_calls additional properties");
    }

    @Test
    void aRefusalNamesFeaturesButNeverCarriesRequestContent() {
        AssistantMessage reply = AssistantMessage.builder().content("").reasoning(ReasoningPart.of(SECRET))
                .toolCalls(toolCallReply().getToolCalls()).build();
        List<String> features = refusal(conversation(reply), agentOptions().replayReasoningContent(null).n(2)
                .extraBody(Map.of("secret-key-name", SECRET)).build(), TOOLS);
        assertThat(features).hasSize(3);
        assertThat(String.join(" ", features)).doesNotContain(SECRET).doesNotContain("secret-key-name")
                .doesNotContain("src/A.java");
    }
}
