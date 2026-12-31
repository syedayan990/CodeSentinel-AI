package io.github.syedayan990.codesentinel.budget;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.content.Media;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Refuses, BEFORE any reservation or provider call, a model request that carries something billable
 * which {@link TokenEstimates} does not count, so the daily reservation can never be silently underestimated.
 *
 * <p>What the estimator counts (and so what is allowed): system / user / assistant / tool messages as text, assistant
 * tool calls (id, type, name, arguments), tool responses, the definitions of the tool callbacks it was given, and an
 * output cap no larger than the reserved output. Everything else that the Spring AI 2.1 OpenAI request mapping
 * ({@code OpenAiChatModel.createRequest}) would serialize as billable content is refused:
 * <ul>
 *   <li>{@code n > 1} (several completions; the reservation covers one);</li>
 *   <li>media or any non-text user content, and any message type other than the four above (the one exception is
 *       {@link #requireAccountableImageRead}: one PNG or JPEG image, counted at a configured bound);</li>
 *   <li>a {@code response_format} other than plain text, a structured-output schema ({@code outputSchema});</li>
 *   <li>an extra request body ({@code extraBody}), audio output or non-text output modalities;</li>
 *   <li>assistant reasoning that would be replayed as {@code reasoning_content} (Spring AI replays it unless
 *       {@code replayReasoningContent} is explicitly FALSE), and extra tool-call properties kept on the assistant
 *       message (see {@link #TOOL_CALL_PROPERTIES_METADATA});</li>
 *   <li>tool definitions in the request that were not counted (Spring AI 2.1 resolves tool definitions only from
 *       tool callbacks, the same source the estimator reads, so this only fails on a wiring mistake);</li>
 *   <li>no output cap, or a cap above the reserved output.</li>
 * </ul>
 *
 * <p>The options checked are the ones the provider receives. Spring AI 2.1 facts this relies on (verified from the
 * 2.1.0 jars): {@code ChatClient} builds every request's options as the model defaults combined with the request's
 * options BEFORE any advisor runs, and {@code OpenAiChatModel} sends a prompt's own options unchanged, falling back to
 * its defaults only when the prompt has none. The model defaults are also checked on their own with
 * {@link #requireAccountableDefaults}, so a billable default can never slip in through a later merge.
 *
 * <p>Refusals throw {@link UnaccountedRequestFeatureException} (a {@link BudgetUnavailableException}: 503
 * {@code TOKEN_BUDGET_UNAVAILABLE}) and log feature NAMES only, never request content.
 */
public final class RequestFeatureGuard {

    private static final Logger log = LoggerFactory.getLogger(RequestFeatureGuard.class);

    /** Where Spring AI 2.1 keeps reasoning text of a provider response on the assistant message. */
    static final String REASONING_METADATA = "reasoningContent";
    /**
     * Where Spring AI 2.1 keeps extra tool-call fields that it replays inside {@code tool_calls}: this assistant
     * metadata key, or a tool-call part's payload of provider {@code OpenAiChatModel.CHAT_COMPLETIONS_PROVIDER} and kind
     * {@code OpenAiChatModel.PAYLOAD_TOOL_CALL_ADDITIONAL_PROPERTIES} (literal read in OpenAiChatModel 2.1.0).
     */
    static final String TOOL_CALL_PROPERTIES_METADATA = "openai.tool_calls.additional_properties";

    private static final Set<MessageType> COUNTED_TYPES =
            Set.of(MessageType.SYSTEM, MessageType.USER, MessageType.ASSISTANT, MessageType.TOOL);

    public static final String IMAGE_READ_PATH = "image-read";
    private static final Set<String> IMAGE_TYPES = Set.of("image/png", "image/jpeg");

    private RequestFeatureGuard() {
    }

    /**
     * Refuses the request unless everything billable in it is counted by the daily reservation.
     *
     * @param path           the call path, for logs ({@code chat}, {@code agent-review}, ...)
     * @param messages       exactly the messages that will be sent
     * @param options        exactly the options that will be sent (after any merge with model defaults)
     * @param reservedOutput the output tokens the reservation includes
     * @param countedTools   the tool callbacks whose definitions the reservation counted
     * @throws UnaccountedRequestFeatureException when something billable is not counted
     */
    public static void requireAccountable(String path, List<Message> messages, ChatOptions options,
                                          long reservedOutput, Collection<? extends ToolCallback> countedTools) {
        check(path, messages, options, reservedOutput, countedTools, 0);
    }

    /**
     * The same checks for the image-read call, which may carry at most one image: PNG or JPEG bytes on a user
     * message. Its tokens cannot be bounded by bytes, so the reservation counts it at a configured per-image bound
     * ({@link TokenEstimates#upperBoundWithImages}). No tools are counted on this path.
     */
    public static void requireAccountableImageRead(List<Message> messages, ChatOptions options, long reservedOutput) {
        check(IMAGE_READ_PATH, messages, options, reservedOutput, List.of(), 1);
    }

    private static void check(String path, List<Message> messages, ChatOptions options, long reservedOutput,
                              Collection<? extends ToolCallback> countedTools, int allowedImages) {
        List<String> problems = new ArrayList<>();
        problems.addAll(messageProblems(messages, options, allowedImages));
        if (options == null) {
            problems.add("no request options");
        } else {
            problems.addAll(optionProblems(options, ""));
            problems.addAll(outputCapProblems(options, reservedOutput));
            problems.addAll(toolProblems(options, countedTools));
        }
        refuseIfAny(path, problems);
    }

    /**
     * Refuses when the model's DEFAULT options carry a billable feature the reservation never counts. The defaults
     * reach the provider through ChatClient's merge, or when a prompt has no options of its own.
     */
    public static void requireAccountableDefaults(String path, ChatOptions defaults) {
        if (defaults == null) {
            return;
        }
        List<String> problems = new ArrayList<>(optionProblems(defaults, "default "));
        if (defaults instanceof ToolCallingChatOptions t && t.getToolCallbacks() != null
                && !t.getToolCallbacks().isEmpty()) {
            problems.add("default tool callbacks");
        }
        refuseIfAny(path, problems);
    }

    private static void refuseIfAny(String path, List<String> problems) {
        if (!problems.isEmpty()) {
            throw refuse(path, problems);
        }
    }

    /** Logs the refusal (feature names only) and returns the exception for the caller to throw. */
    public static UnaccountedRequestFeatureException refuse(String path, List<String> features) {
        log.error("Model request refused before any provider call: billable features the daily token budget "
                + "does not count. path={} features={}", path, features);
        return new UnaccountedRequestFeatureException(path, features);
    }

    static List<String> messageProblems(List<Message> messages, ChatOptions options) {
        return messageProblems(messages, options, 0);
    }

    static List<String> messageProblems(List<Message> messages, ChatOptions options, int allowedImages) {
        List<String> problems = new ArrayList<>();
        if (messages == null) {
            return problems;
        }
        boolean replayOff = options instanceof OpenAiChatOptions o
                && Boolean.FALSE.equals(o.getReplayReasoningContent());
        int images = 0;
        for (int i = 0; i < messages.size(); i++) {
            Message m = messages.get(i);
            if (m == null) {
                continue;
            }
            String where = "messages[" + i + "]";
            if (!COUNTED_TYPES.contains(m.getMessageType())) {
                problems.add(where + ".type=" + m.getMessageType());
            }
            if (m instanceof UserMessage u && u.getMedia() != null && !u.getMedia().isEmpty()) {
                if (allowedImages == 0) {
                    problems.add(where + ".media");
                } else {
                    for (Media media : u.getMedia()) {
                        if (isImageBytes(media)) {
                            images++;
                        } else {
                            problems.add(where + ".media type=" + (media == null ? null : media.getMimeType()));
                        }
                    }
                }
            }
            if (m instanceof AssistantMessage a) {
                if (!replayOff && hasReasoning(a)) {
                    problems.add(where + ".reasoning_content (replayReasoningContent is not false)");
                }
                if (hasToolCallProperties(a)) {
                    problems.add(where + ".tool_calls additional properties");
                }
            }
        }
        if (images > allowedImages) {
            problems.add("images=" + images + " > allowed " + allowedImages);
        }
        return problems;
    }

    // Bytes only: a URL would let the provider fetch something the reservation never saw.
    private static boolean isImageBytes(Media media) {
        return media != null && media.getMimeType() != null && media.getData() instanceof byte[]
                && IMAGE_TYPES.contains(media.getMimeType().getType() + "/" + media.getMimeType().getSubtype());
    }

    private static boolean hasToolCallProperties(AssistantMessage a) {
        if (a.getMetadata() != null && a.getMetadata().get(TOOL_CALL_PROPERTIES_METADATA) instanceof Map<?, ?> extra
                && !extra.isEmpty()) {
            return true;
        }
        if (a.getParts() == null) {
            return false;
        }
        for (Object part : a.getParts()) {
            if (part instanceof ToolCallPart t && t.payload() != null
                    && OpenAiChatModel.CHAT_COMPLETIONS_PROVIDER.equals(t.payload().provider())
                    && OpenAiChatModel.PAYLOAD_TOOL_CALL_ADDITIONAL_PROPERTIES.equals(t.payload().kind())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasReasoning(AssistantMessage a) {
        if (a.getReasoning() != null && !a.getReasoning().isEmpty()) {
            return true;
        }
        return a.getMetadata() != null && a.getMetadata().get(REASONING_METADATA) instanceof String s
                && StringUtils.hasText(s);
    }

    static List<String> optionProblems(ChatOptions options, String prefix) {
        List<String> problems = new ArrayList<>();
        if (!(options instanceof OpenAiChatOptions o)) {
            return problems;
        }
        if (o.getN() != null && o.getN() > 1) {
            problems.add(prefix + "n=" + o.getN());
        }
        if (o.getResponseFormat() != null
                && o.getResponseFormat().getType() != OpenAiChatModel.ResponseFormat.Type.TEXT) {
            problems.add(prefix + "response_format=" + o.getResponseFormat().getType());
        }
        if (StringUtils.hasText(o.getOutputSchema())) {
            problems.add(prefix + "output_schema");
        }
        if (o.getExtraBody() != null && !o.getExtraBody().isEmpty()) {
            problems.add(prefix + "extra_body");
        }
        if (o.getOutputAudio() != null) {
            problems.add(prefix + "audio");
        }
        if (o.getOutputModalities() != null
                && o.getOutputModalities().stream().anyMatch(mod -> !"text".equalsIgnoreCase(mod))) {
            problems.add(prefix + "modalities=" + o.getOutputModalities());
        }
        return problems;
    }

    private static List<String> outputCapProblems(ChatOptions options, long reservedOutput) {
        List<Integer> caps = new ArrayList<>();
        if (options instanceof OpenAiChatOptions o) {
            caps.add(o.getMaxCompletionTokens());
            caps.add(o.getMaxTokens());
        } else {
            caps.add(options.getMaxTokens());
        }
        caps.removeIf(Objects::isNull);
        if (caps.isEmpty()) {
            return List.of("no output token limit");
        }
        List<String> problems = new ArrayList<>();
        for (Integer cap : caps) {
            if (cap > reservedOutput) {
                problems.add("output limit " + cap + " > reserved " + reservedOutput);
            }
        }
        return problems;
    }

    private static List<String> toolProblems(ChatOptions options, Collection<? extends ToolCallback> countedTools) {
        List<String> sent = names(TokenEstimates.toolDefinitions(options));
        List<String> counted = new ArrayList<>();
        if (countedTools != null) {
            countedTools.forEach(t -> counted.add(t == null || t.getToolDefinition() == null
                    ? "?" : t.getToolDefinition().name()));
        }
        List<String> uncounted = new ArrayList<>(sent);
        counted.forEach(uncounted::remove);          // multiset difference: a duplicate is uncounted too
        return uncounted.isEmpty() ? List.of() : List.of("tools not counted " + uncounted);
    }

    private static List<String> names(List<ToolDefinition> definitions) {
        List<String> names = new ArrayList<>();
        definitions.forEach(d -> names.add(d == null ? "?" : d.name()));
        return names;
    }
}
