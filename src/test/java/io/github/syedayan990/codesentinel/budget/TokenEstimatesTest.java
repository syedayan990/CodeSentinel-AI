package io.github.syedayan990.codesentinel.budget;

import io.github.syedayan990.codesentinel.agent.TokenBudget;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static io.github.syedayan990.codesentinel.budget.TokenEstimates.MESSAGE_OVERHEAD;
import static io.github.syedayan990.codesentinel.budget.TokenEstimates.REQUEST_OVERHEAD;
import static io.github.syedayan990.codesentinel.budget.TokenEstimates.TOOL_CALL_OVERHEAD;
import static io.github.syedayan990.codesentinel.budget.TokenEstimates.TOOL_DEFINITION_OVERHEAD;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The conservative daily-reservation upper bound counts every UTF-8 byte a request carries (roles,
 * text, tool calls, tool responses, tool definitions) plus the documented overheads and the output allowance.
 * Expected values are computed from real UTF-8 byte counts, not hand arithmetic.
 */
class TokenEstimatesTest {

    private static long b(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    private static ToolDefinition tool(String name, String description, String schema) {
        return ToolDefinition.builder().name(name).description(description).inputSchema(schema).build();
    }

    private static ToolCallback callback(ToolDefinition definition) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                return "{}";
            }
        };
    }

    @Test
    void anEmptyRequestIsTheRequestOverheadPlusTheOutputAllowance() {
        assertThat(TokenEstimates.upperBound(List.of(), List.of(), 0)).isEqualTo(REQUEST_OVERHEAD);
        assertThat(TokenEstimates.upperBound(List.of(), List.of(), 1000)).isEqualTo(REQUEST_OVERHEAD + 1000);
        assertThat(TokenEstimates.upperBound(null, null, 1000)).isEqualTo(REQUEST_OVERHEAD + 1000);
        assertThat(TokenEstimates.upperBound(List.of(), List.of(), -5)).isEqualTo(REQUEST_OVERHEAD);   // never negative
        // an empty message still pays its framing and its role
        assertThat(TokenEstimates.upperBound(List.of(new UserMessage("")), List.of(), 0))
                .isEqualTo(REQUEST_OVERHEAD + MESSAGE_OVERHEAD + b("user"));
    }

    @Test
    void eachImageAddsTheConfiguredBoundOnTopOfTheTextBound() {
        List<Message> messages = List.of(new SystemMessage("s"), new UserMessage("Read this image."));
        long text = TokenEstimates.upperBound(messages, List.of(), 1500);
        assertThat(TokenEstimates.upperBoundWithImages(messages, 1, 4000, 1500)).isEqualTo(text + 4000);
        assertThat(TokenEstimates.upperBoundWithImages(messages, 0, 4000, 1500)).isEqualTo(text);
        assertThat(TokenEstimates.upperBoundWithImages(messages, -1, -4000, 1500)).isEqualTo(text);   // never less
    }

    @Test
    void asciiAndMultiByteTextIsCountedInUtf8BytesNotCharacters() {
        String ascii = "abcd";
        String multi = "é中😀";          // 2 + 3 + 4 bytes, but only 4 Java chars and 3 code points
        assertThat(b(multi)).isEqualTo(9);
        assertThat(multi.length()).isEqualTo(4);

        assertThat(TokenEstimates.upperBound(List.of(new UserMessage(ascii)), List.of(), 1000))
                .isEqualTo(REQUEST_OVERHEAD + 1000 + MESSAGE_OVERHEAD + b("user") + 4);
        long multiBound = TokenEstimates.upperBound(List.of(new UserMessage(multi)), List.of(), 1000);
        assertThat(multiBound).isEqualTo(REQUEST_OVERHEAD + 1000 + MESSAGE_OVERHEAD + b("user") + 9);
        // the content part alone is never below one token per byte, so never below chars or code points
        assertThat(multiBound - REQUEST_OVERHEAD - 1000 - MESSAGE_OVERHEAD - b("user"))
                .isGreaterThanOrEqualTo(multi.length())
                .isGreaterThanOrEqualTo(multi.codePointCount(0, multi.length()));

        assertThat(TokenEstimates.embeddingUpperBound("")).isEqualTo(MESSAGE_OVERHEAD + REQUEST_OVERHEAD);
        assertThat(TokenEstimates.embeddingUpperBound(ascii)).isEqualTo(4 + MESSAGE_OVERHEAD + REQUEST_OVERHEAD);
        assertThat(TokenEstimates.embeddingUpperBound(multi)).isEqualTo(9 + MESSAGE_OVERHEAD + REQUEST_OVERHEAD);
        assertThat(TokenEstimates.embeddingUpperBound(null)).isEqualTo(MESSAGE_OVERHEAD + REQUEST_OVERHEAD);
    }

    @Test
    void everyMessageRoleIsCounted() {
        for (Message m : List.of(new SystemMessage("x"), new UserMessage("x"), new AssistantMessage("x"))) {
            assertThat(TokenEstimates.upperBound(List.of(m), List.of(), 0)).as(m.getMessageType().getValue())
                    .isEqualTo(REQUEST_OVERHEAD + MESSAGE_OVERHEAD + 1 + b(m.getMessageType().getValue()));
        }
    }

    @Test
    void toolCallsAndToolResponsesAreCountedInFull() {
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall("call_1", "function", "readFile",
                "{\"path\":\"src/Ä.java\"}");
        AssistantMessage assistant = AssistantMessage.builder().content("").toolCalls(List.of(call)).build();
        ToolResponseMessage responses = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse("call_1", "readFile", "class Ä { /* ü */ }"),
                new ToolResponseMessage.ToolResponse("call_2", "searchCode", "[]"))).build();

        long expectedAssistant = MESSAGE_OVERHEAD + b("assistant")
                + TOOL_CALL_OVERHEAD + b("call_1") + b("function") + b("readFile") + b("{\"path\":\"src/Ä.java\"}");
        long expectedResponses = MESSAGE_OVERHEAD + b("tool") + b(responses.getText() == null ? "" : responses.getText())
                + (MESSAGE_OVERHEAD + b("tool") + b("call_1") + b("readFile") + b("class Ä { /* ü */ }"))
                + (MESSAGE_OVERHEAD + b("tool") + b("call_2") + b("searchCode") + b("[]"));

        assertThat(TokenEstimates.upperBound(List.of(assistant), List.of(), 0))
                .isEqualTo(REQUEST_OVERHEAD + expectedAssistant);
        assertThat(TokenEstimates.upperBound(List.of(responses), List.of(), 0))
                .isEqualTo(REQUEST_OVERHEAD + expectedResponses);
    }

    @Test
    void toolDefinitionsAreCountedWhetherGivenDirectlyAsCallbacksOrInTheRequestOptions() {
        ToolDefinition read = tool("readFile", "Reads one file of the PR", "{\"type\":\"object\",\"properties\":{}}");
        ToolDefinition search = tool("searchCode", "Searches the index — ünïcode", "{\"type\":\"object\"}");
        long expectedTools = TOOL_DEFINITION_OVERHEAD + b("readFile") + b("Reads one file of the PR")
                + b("{\"type\":\"object\",\"properties\":{}}")
                + TOOL_DEFINITION_OVERHEAD + b("searchCode") + b("Searches the index — ünïcode") + b("{\"type\":\"object\"}");

        assertThat(TokenEstimates.upperBound(List.of(), List.of(read, search), 1000))
                .isEqualTo(REQUEST_OVERHEAD + 1000 + expectedTools);
        assertThat(TokenEstimates.upperBoundForCallbacks(List.of(), List.of(callback(read), callback(search)), 1000))
                .isEqualTo(REQUEST_OVERHEAD + 1000 + expectedTools);

        // tools carried in the request options (how a ChatClient request would hold them)
        ChatOptions withTools = OpenAiChatOptions.builder().toolCallbacks(List.of(callback(read), callback(search))).build();
        assertThat(TokenEstimates.toolDefinitions(withTools)).containsExactly(read, search);
        assertThat(TokenEstimates.toolDefinitions(ChatOptions.builder().build())).isEmpty();
        assertThat(TokenEstimates.toolDefinitions(null)).isEmpty();
    }

    // relation to the run budget

    @Test
    void theDailyBoundIsNeverBelowTheRunLevelEstimateOfTheSameRequest() {
        TokenBudget run = new TokenBudget(60_000, 20_000, 1_000);
        for (String text : List.of("", "a", "abcd", "é中😀", "x".repeat(10_001), "{\"k\":[1,2,3]}".repeat(300))) {
            List<Message> messages = List.of(new SystemMessage("You are a reviewer."), new UserMessage(text));
            long bytes = b("You are a reviewer.") + b(text);
            long runReservation = run.estimate(bytes, messages.size()) + 1_000L;
            assertThat(TokenEstimates.upperBound(messages, List.of(), 1_000)).as("len " + text.length())
                    .isGreaterThanOrEqualTo(runReservation)
                    .isGreaterThanOrEqualTo(bytes + 1_000);           // content tokens <= bytes, plus output
        }
    }
}
