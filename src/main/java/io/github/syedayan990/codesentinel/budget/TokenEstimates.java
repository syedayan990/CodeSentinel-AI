package io.github.syedayan990.codesentinel.budget;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Daily-budget reservation sizes: a conservative UPPER BOUND on the tokens one request can be billed, so
 * that admission against the daily limit holds for actual usage, not only for an estimate.
 *
 * <p><b>Why bytes bound tokens.</b> OpenAI's chat and embedding models use byte-level BPE tokenizers: every content
 * token stands for at least one UTF-8 byte, so the content of a request can never be more tokens than it has
 * bytes. What the provider adds on top (role markers, message separators, the rendering of tool definitions and
 * tool calls, reply priming) is covered by the fixed overheads below.
 *
 * <p><b>What is counted</b>, mirroring how Spring AI's OpenAI client serializes a chat request: per message its
 * role and text; per assistant tool call its id, type, function name and arguments; per tool response its call id,
 * name and data (each becomes its own {@code tool} message); per tool definition its name, description and JSON
 * input schema; plus the maximum output allowance ({@code max_completion_tokens}).
 *
 * <p><b>The overhead constants are conservative ASSUMPTIONS, not provider guarantees.</b> OpenAI documents about 3-4
 * framing tokens per message; the values here are several times that. If a provider ever bills more than a
 * reservation, the ledger still charges the real figure, counts the excess as overage and logs an ERROR (see
 * {@link RedisDailyTokenLedger}), so a wrong assumption is visible rather than hidden.
 *
 * <p>The agent's RUN budget ({@code agent.TokenBudget}) keeps its own, smaller 2-bytes-per-token
 * estimate; only the shared daily admission uses this bound.
 */
public final class TokenEstimates {

    /** Role marker and separators of one message (OpenAI documents ~3-4). */
    public static final int MESSAGE_OVERHEAD = 16;

    /** Wrapper of one tool definition when the provider renders the tool list (beyond its name/description/schema). */
    public static final int TOOL_DEFINITION_OVERHEAD = 32;

    /** Framing of one assistant tool call (beyond its id, type, name and arguments). */
    public static final int TOOL_CALL_OVERHEAD = 16;

    /** Per request: reply priming and any fixed preamble. */
    public static final int REQUEST_OVERHEAD = 64;

    private TokenEstimates() {
    }

    /**
     * Upper bound for one chat request: every message (role, text, tool calls, tool responses), every tool
     * definition, the per-request overhead and {@code maxOutputTokens}.
     */
    public static long upperBound(List<Message> messages, Collection<ToolDefinition> tools, long maxOutputTokens) {
        long total = REQUEST_OVERHEAD + Math.max(0, maxOutputTokens);
        if (messages != null) {
            for (Message m : messages) {
                total += message(m);
            }
        }
        if (tools != null) {
            for (ToolDefinition t : tools) {
                total += tool(t);
            }
        }
        return total;
    }

    /**
     * Upper bound for a request that also carries images. Image bytes say nothing about what the provider bills
     * for an image, so each one is counted at {@code perImageTokens}, a configured bound.
     */
    public static long upperBoundWithImages(List<Message> messages, int images, long perImageTokens,
                                            long maxOutputTokens) {
        return upperBound(messages, List.of(), maxOutputTokens)
                + (long) Math.max(0, images) * Math.max(0, perImageTokens);
    }

    /** Upper bound for a request whose tools are given as callbacks (the agent loops). */
    public static long upperBoundForCallbacks(List<Message> messages, Collection<? extends ToolCallback> tools,
                                              long maxOutputTokens) {
        return upperBound(messages, definitions(tools), maxOutputTokens);
    }

    /** Upper bound for an embedding of {@code text}: no output, one input. */
    public static long embeddingUpperBound(String text) {
        return utf8(text) + MESSAGE_OVERHEAD + REQUEST_OVERHEAD;
    }

    /** The tool definitions a request carries in its options (none when it carries no tools). */
    public static List<ToolDefinition> toolDefinitions(ChatOptions options) {
        if (options instanceof ToolCallingChatOptions tco && tco.getToolCallbacks() != null) {
            return definitions(tco.getToolCallbacks());
        }
        return List.of();
    }

    static long message(Message m) {
        if (m == null) {
            return 0;
        }
        long n = MESSAGE_OVERHEAD + utf8(m.getText());
        if (m.getMessageType() != null) {
            n += utf8(m.getMessageType().getValue());
        }
        if (m instanceof AssistantMessage a && a.hasToolCalls()) {
            for (AssistantMessage.ToolCall c : a.getToolCalls()) {
                n += TOOL_CALL_OVERHEAD + utf8(c.id()) + utf8(c.type()) + utf8(c.name()) + utf8(c.arguments());
            }
        }
        if (m instanceof ToolResponseMessage t && t.getResponses() != null) {
            for (ToolResponseMessage.ToolResponse r : t.getResponses()) {
                // each response is sent as its own "tool" message
                n += MESSAGE_OVERHEAD + utf8("tool") + utf8(r.id()) + utf8(r.name()) + utf8(r.responseData());
            }
        }
        return n;
    }

    static long tool(ToolDefinition t) {
        if (t == null) {
            return 0;
        }
        return TOOL_DEFINITION_OVERHEAD + utf8(t.name()) + utf8(t.description()) + utf8(t.inputSchema());
    }

    private static List<ToolDefinition> definitions(Collection<? extends ToolCallback> callbacks) {
        List<ToolDefinition> out = new ArrayList<>();
        if (callbacks != null) {
            for (ToolCallback cb : callbacks) {
                if (cb != null && cb.getToolDefinition() != null) {
                    out.add(cb.getToolDefinition());
                }
            }
        }
        return out;
    }

    // settlement (what was actually used)

    /**
     * The provider-reported total when it is reliable (prompt and completion present, prompt positive), else
     * {@code fallback}. Same rule as {@code TokenBudget.settle}: missing usage is never treated as zero.
     */
    public static long chargedTokens(Usage usage, long fallback) {
        if (usage == null) {
            return fallback;
        }
        Integer prompt = usage.getPromptTokens();
        Integer completion = usage.getCompletionTokens();
        if (prompt == null || completion == null || prompt <= 0 || completion < 0) {
            return fallback;
        }
        return (long) prompt + completion;
    }

    /** Embedding usage: prompt tokens (or the total) when reported and positive, else {@code fallback}. */
    public static long embeddingTokens(Usage usage, long fallback) {
        if (usage == null) {
            return fallback;
        }
        Integer prompt = usage.getPromptTokens();
        if (prompt != null && prompt > 0) {
            return prompt;
        }
        Integer total = usage.getTotalTokens();
        return total != null && total > 0 ? total : fallback;
    }

    static long utf8(String s) {
        return s == null ? 0 : s.getBytes(StandardCharsets.UTF_8).length;
    }
}
