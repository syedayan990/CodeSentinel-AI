package io.github.syedayan990.codesentinel.observability;

import io.github.syedayan990.codesentinel.rag.api.ChatAnswer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The one entry point for CodeSentinel business metrics (Micrometer; exported by the Prometheus registry).
 *
 * <ul>
 *   <li>{@value #CHAT_ANSWERS} (counter): tags {@code answered_by}, {@code channel};</li>
 *   <li>{@value #LLM_TOKENS} (counter): tags {@code model}, {@code type} (input|output|total), {@code operation};</li>
 *   <li>{@value #LLM_COST} (counter, USD): tags {@code model}, {@code user} (numeric internal id, capped by
 *       {@link UserTagLimiter});</li>
 *   <li>{@value #MCP_TOOL} (timer with histogram): tags {@code tool}, {@code outcome}.</li>
 * </ul>
 *
 * <p>Privacy: no tag or log line ever carries a question, prompt, answer, source code, repository name, file path,
 * login, email, token or secret. Every tag value comes from a fixed set (or the numeric user id).
 *
 * <p>Metrics never break a request: every method swallows its own failures.
 */
@Component
public class CodeSentinelMetrics {

    private static final Logger log = LoggerFactory.getLogger(CodeSentinelMetrics.class);

    static final String PREFIX = "codesentinel.";
    public static final String CHAT_ANSWERS = "codesentinel.chat.answers";
    public static final String CHAT_TRUNCATED = "codesentinel.chat.truncated";
    public static final String LLM_TOKENS = "codesentinel.llm.tokens";
    public static final String LLM_COST = "codesentinel.llm.cost.usd";
    public static final String MCP_TOOL = "codesentinel.mcp.tool";

    static final String USER_TAG = "user";
    static final String OTHER = "other";
    static final String UNKNOWN = "unknown";

    public static final String CHANNEL_SYNC = "sync";
    public static final String CHANNEL_STREAM = "stream";

    public static final String OP_CHAT = "chat";
    public static final String OP_REVIEW = "review";
    public static final String OP_ACTION_DRAFT = "action_draft";
    public static final String OP_EMBEDDING = "embedding";
    /** The search-query rewrite of a Hinglish or follow-up question. */
    public static final String OP_QUERY_REWRITE = "query_rewrite";
    public static final String QUERY_REWRITES = "codesentinel.rag.query.rewrites";
    /** The optional model classifier of the input guard (its own budget operation). */
    public static final String OP_GUARD_CLASSIFIER = "guard_classifier";
    public static final String GUARD_BLOCKED = "codesentinel.guard.blocked";
    public static final String GUARD_CLASSIFIER = "codesentinel.guard.classifier";
    static final Set<String> GUARD_LAYERS = Set.of("regex", "normalized", "decoded", "classifier", "hidden_text");
    static final Set<String> GUARD_SURFACES = Set.of("question", "thread", "goal", "image");
    static final Set<String> CLASSIFIER_OUTCOMES = Set.of("injection", "safe", "error", "timeout", "budget", "busy");

    public static final String OUTCOME_OK = "ok";
    public static final String OUTCOME_DENIED = "denied";
    public static final String OUTCOME_ERROR = "error";

    static final Set<String> ANSWERED_BY = Set.of(ChatAnswer.BY_LLM, ChatAnswer.BY_NOT_FOUND_GATE,
            ChatAnswer.BY_CACHE, ChatAnswer.BY_SEMANTIC_CACHE, ChatAnswer.BY_SYMBOL_INDEX,
            ChatAnswer.BY_TECHNOLOGY_CHECK);
    static final Set<String> CHANNELS = Set.of(CHANNEL_SYNC, CHANNEL_STREAM);
    /** Reading an image into the question box (its own budget operation). */
    public static final String OP_IMAGE_READ = "image_read";
    public static final String IMAGE_READS = "codesentinel.image.reads";
    static final Set<String> IMAGE_READ_OUTCOMES = Set.of("read", "no_content", "blocked", "invalid_image",
            "too_large", "budget", "rate_limited", "provider_error");
    static final Set<String> OPERATIONS = Set.of(OP_CHAT, OP_REVIEW, OP_ACTION_DRAFT, OP_EMBEDDING, OP_QUERY_REWRITE,
            OP_GUARD_CLASSIFIER, OP_IMAGE_READ);
    static final Set<String> MCP_TOOLS = Set.of("listRepos", "searchCode", "findSymbol", "readFileLines");
    static final Set<String> OUTCOMES = Set.of(OUTCOME_OK, OUTCOME_DENIED, OUTCOME_ERROR);

    private static final double PER_MILLION = 1_000_000d;
    private static final int MAX_WARNED_MODELS = 32;
    private static final int MAX_MODEL_ID_IN_LOG = 64;

    /** For test constructors of the hooked classes: records into a registry nobody reads. */
    public static final CodeSentinelMetrics NOOP =
            new CodeSentinelMetrics(new CompositeMeterRegistry(), ObservabilityProperties.defaults());

    private final MeterRegistry registry;
    private final ObservabilityProperties props;
    private final Set<String> warnedModels = ConcurrentHashMap.newKeySet();

    @Autowired
    public CodeSentinelMetrics(MeterRegistry registry, ObservabilityProperties props) {
        this.registry = registry;
        this.props = props;
    }

    /** One answered chat request. {@code answeredBy} outside the known routes is counted as {@code other}. */
    public void chatAnswered(String answeredBy, String channel) {
        try {
            Counter.builder(CHAT_ANSWERS)
                    .description("Answered chat requests by the route that produced the answer")
                    .tag("answered_by", known(answeredBy, ANSWERED_BY))
                    .tag("channel", known(channel, CHANNELS))
                    .register(registry)
                    .increment();
        } catch (RuntimeException e) {
            log.debug("chat answer metric not recorded: {}", e.getClass().getSimpleName());
        }
    }

    /**
     * A chat answer stopped at the output-token limit ({@code finish_reason = length}).
     * {@code outcome} is {@code partial} (text was returned, marked truncated) or {@code empty} (ANSWER_TOO_LONG).
     * Tags are low-cardinality; no question or answer text.
     */
    public void chatTruncated(String channel, boolean withText) {
        try {
            Counter.builder(CHAT_TRUNCATED)
                    .description("Chat answers cut short by the output-token limit")
                    .tag("channel", known(channel, CHANNELS))
                    .tag("outcome", withText ? "partial" : "empty")
                    .register(registry)
                    .increment();
        } catch (RuntimeException e) {
            log.debug("chat truncation metric not recorded: {}", e.getClass().getSimpleName());
        }
    }

    /**
     * One query-rewrite decision. {@code outcome}: {@code rewritten}, {@code skipped} (not
     * needed) or a fallback reason ({@code error}, {@code timeout}, {@code budget}, {@code invalid}, {@code unsafe},
     * {@code busy}). Fixed, low-cardinality values; no question or query text.
     */
    /**
     * One user text blocked by the input guard. {@code layer}: regex, normalized, decoded, classifier or
     * hidden_text; {@code surface}: question, thread or goal. Fixed values only; never the text.
     */
    public void guardBlocked(String layer, String surface) {
        try {
            Counter.builder(GUARD_BLOCKED)
                    .description("User texts blocked by the input guard, by detection layer")
                    .tag("layer", known(layer, GUARD_LAYERS))
                    .tag("surface", known(surface, GUARD_SURFACES))
                    .register(registry)
                    .increment();
        } catch (RuntimeException e) {
            log.debug("guard metric not recorded: {}", e.getClass().getSimpleName());
        }
    }

    /**
     * One decision of the optional guard classifier. {@code outcome}: injection, safe, or why it failed open
     * (error, timeout, budget, busy). Fixed values only; never the text.
     */
    public void guardClassifier(String outcome) {
        try {
            Counter.builder(GUARD_CLASSIFIER)
                    .description("Input-guard classifier decisions; failures fall back to the pattern verdict")
                    .tag("outcome", known(outcome, CLASSIFIER_OUTCOMES))
                    .register(registry)
                    .increment();
        } catch (RuntimeException e) {
            log.debug("guard classifier metric not recorded: {}", e.getClass().getSimpleName());
        }
    }

    /** One image read by outcome. Fixed values only; never the image or its text. */
    public void imageRead(String outcome) {
        try {
            Counter.builder(IMAGE_READS)
                    .description("Images read into the question box by outcome")
                    .tag("outcome", known(outcome, IMAGE_READ_OUTCOMES))
                    .register(registry)
                    .increment();
        } catch (RuntimeException e) {
            log.debug("image read metric not recorded: {}", e.getClass().getSimpleName());
        }
    }

    public void queryRewrite(String outcome) {
        try {
            Counter.builder(QUERY_REWRITES)
                    .description("Search-query rewrites of chat questions by outcome")
                    .tag("outcome", known(outcome, REWRITE_OUTCOMES))
                    .register(registry)
                    .increment();
        } catch (RuntimeException e) {
            log.debug("query rewrite metric not recorded: {}", e.getClass().getSimpleName());
        }
    }

    static final Set<String> REWRITE_OUTCOMES =
            Set.of("rewritten", "skipped", "error", "timeout", "budget", "invalid", "unsafe", "busy");

    /**
     * Provider-reported usage of one model call, as Spring AI exposes it. Cost is recorded only when distinct input
     * and output counts are reported (embeddings: input only, output is 0 by definition). If only a total is
     * reported it is recorded as {@code type=total} and no cost is computed. Null or empty usage records nothing:
     * token counts are never invented.
     */
    public void llmUsage(Long userId, String model, Usage usage, String operation) {
        try {
            if (usage == null || usage instanceof EmptyUsage) {
                return;
            }
            Integer prompt = usage.getPromptTokens();
            Integer completion = usage.getCompletionTokens();
            Integer total = usage.getTotalTokens();
            boolean embedding = OP_EMBEDDING.equals(operation);
            if (embedding && positive(prompt)) {
                record(userId, model, prompt, 0L, cached(usage, prompt), operation);
            } else if (!embedding && nonNegative(prompt) && nonNegative(completion) && prompt + completion > 0) {
                record(userId, model, prompt, completion, cached(usage, prompt), operation);
            } else if (positive(total)) {
                totalOnly(model, total, operation);
            }
        } catch (RuntimeException e) {
            log.debug("LLM usage metric not recorded: {}", e.getClass().getSimpleName());
        }
    }

    /** Distinct input and output token counts of one model call; records tokens and, if the model is priced, cost. */
    public void llmUsage(long userId, String model, long inputTokens, long outputTokens, String operation) {
        try {
            if (inputTokens < 0 || outputTokens < 0 || inputTokens + outputTokens == 0) {
                return;
            }
            record(userId, model, inputTokens, outputTokens, 0L, operation);
        } catch (RuntimeException e) {
            log.debug("LLM usage metric not recorded: {}", e.getClass().getSimpleName());
        }
    }

    private void record(Long userId, String rawModel, long input, long output, long cachedInput, String operation) {
        String model = canonicalModel(rawModel);
        String op = known(operation, OPERATIONS);
        tokens(model, "input", op).increment(input);
        if (output > 0 || !OP_EMBEDDING.equals(op)) {
            tokens(model, "output", op).increment(output);
        }
        ObservabilityProperties.ModelPrice price = props.pricing().get(model);
        if (price == null) {
            warnUnpriced(rawModel);
            return;
        }
        double usd = cost(price, input, output, cachedInput);
        Counter.builder(LLM_COST)
                .description("Estimated model cost in USD (configured prices x provider-reported tokens)")
                .baseUnit("usd")
                .tag("model", model)
                .tag(USER_TAG, userTag(userId))
                .register(registry)
                .increment(usd);
    }

    private void totalOnly(String rawModel, long total, String operation) {
        // input/output split unknown: no USD cost, because input and output prices differ
        tokens(canonicalModel(rawModel), "total", known(operation, OPERATIONS)).increment(total);
    }

    private Counter tokens(String model, String type, String operation) {
        return Counter.builder(LLM_TOKENS)
                .description("Provider-reported model tokens")
                .baseUnit("tokens")
                .tag("model", model)
                .tag("type", type)
                .tag("operation", operation)
                .register(registry);
    }

    /**
     * USD for one call. Cached prompt tokens are charged at the cached price when one is configured and the provider
     * reported them; otherwise every prompt token is charged at the input price.
     */
    static double cost(ObservabilityProperties.ModelPrice price, long input, long output, long cachedInput) {
        long cached = price.cachedInputPerMillion() == null ? 0L : Math.max(0L, Math.min(cachedInput, input));
        double usd = (input - cached) * price.inputPerMillion()
                + output * price.outputPerMillion();
        if (cached > 0) {
            usd += cached * price.cachedInputPerMillion();
        }
        return usd / PER_MILLION;
    }

    private static long cached(Usage usage, int prompt) {
        Long cached = usage.getCacheReadInputTokens();
        return cached == null || cached < 0 || cached > prompt ? 0L : cached;
    }

    /** Canonical model tag: a priced model or its alias target; anything else is {@code other}. */
    String canonicalModel(String rawModel) {
        if (rawModel == null || rawModel.isBlank()) {
            return UNKNOWN;
        }
        String m = rawModel.strip().toLowerCase(Locale.ROOT);
        String alias = props.modelAliases().get(m);
        if (alias != null) {
            return alias;
        }
        return props.pricing().containsKey(m) ? m : OTHER;
    }

    private void warnUnpriced(String rawModel) {
        String id = rawModel == null ? "null" : rawModel.strip();
        if (id.length() > MAX_MODEL_ID_IN_LOG) {
            id = id.substring(0, MAX_MODEL_ID_IN_LOG);
        }
        id = id.replaceAll("[^A-Za-z0-9._:-]", "?");
        if (warnedModels.size() < MAX_WARNED_MODELS && warnedModels.add(id)) {
            log.warn("No price configured for model '{}': tokens are counted, cost is not "
                    + "(add it to app.observability.pricing or model-aliases)", id);
        }
    }

    static String userTag(Long userId) {
        return userId == null || userId <= 0 ? UNKNOWN : Long.toString(userId);
    }

    /** One MCP tool call. Unknown tool names are {@code other}; unknown outcomes are {@code error}. */
    public void mcpToolCall(String tool, String outcome, Duration duration) {
        try {
            Timer.builder(MCP_TOOL)
                    .description("MCP tool calls")
                    .tag("tool", known(tool, MCP_TOOLS))
                    .tag("outcome", OUTCOMES.contains(outcome) ? outcome : OUTCOME_ERROR)
                    .publishPercentileHistogram()
                    .register(registry)
                    .record(duration == null || duration.isNegative() ? Duration.ZERO : duration);
        } catch (RuntimeException e) {
            log.debug("MCP tool metric not recorded: {}", e.getClass().getSimpleName());
        }
    }

    static String known(String value, Set<String> allowed) {
        return value != null && allowed.contains(value) ? value : OTHER;
    }

    private static boolean positive(Integer v) {
        return v != null && v > 0;
    }

    private static boolean nonNegative(Integer v) {
        return v != null && v >= 0;
    }
}
