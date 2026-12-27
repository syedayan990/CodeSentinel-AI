package in.CodeSentinel.CodeSentinel_AI.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.EmptyUsage;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * Part 12: {@link CodeSentinelMetrics} and {@link UserTagLimiter} against a {@link SimpleMeterRegistry}.
 * Pure unit test: no Spring context, database, Redis or network.
 */
class CodeSentinelMetricsTest {

    private static final ObservabilityProperties.ModelPrice MINI = new ObservabilityProperties.ModelPrice(0.75, 0.075, 4.50);
    private static final ObservabilityProperties.ModelPrice NANO = new ObservabilityProperties.ModelPrice(0.20, 0.02, 1.25);
    private static final ObservabilityProperties.ModelPrice EMBED = new ObservabilityProperties.ModelPrice(0.02, null, 0.0);

    private SimpleMeterRegistry registry;
    private CodeSentinelMetrics metrics;

    private static ObservabilityProperties props(int maxUsers) {
        return new ObservabilityProperties(maxUsers,
                Map.of("gpt-5.4-mini", MINI, "gpt-5.4-nano", NANO, "text-embedding-3-small", EMBED),
                Map.of("gpt-5.4-mini-2026-03-17", "gpt-5.4-mini"),
                null);
    }

    @BeforeEach
    void setUp() {
        newMetrics(100);
    }

    private void newMetrics(int maxUsers) {
        ObservabilityProperties p = props(maxUsers);
        registry = new SimpleMeterRegistry();
        registry.config().meterFilter(new UserTagLimiter(p.maxUserTagValues()));
        metrics = new CodeSentinelMetrics(registry, p);
    }

    private double cost(String model, String user) {
        Counter c = registry.find(CodeSentinelMetrics.LLM_COST).tag("model", model).tag("user", user).counter();
        return c == null ? 0 : c.count();
    }

    private double tokens(String model, String type, String operation) {
        Counter c = registry.find(CodeSentinelMetrics.LLM_TOKENS)
                .tag("model", model).tag("type", type).tag("operation", operation).counter();
        return c == null ? 0 : c.count();
    }

    // ------------------------------------------------------------------ answer-policy fix issue 7

    @Test
    void truncatedAnswersAreCountedByChannelAndOutcomeOnly() {
        metrics.chatTruncated(CodeSentinelMetrics.CHANNEL_SYNC, true);
        metrics.chatTruncated(CodeSentinelMetrics.CHANNEL_STREAM, false);
        metrics.chatTruncated(CodeSentinelMetrics.CHANNEL_STREAM, false);
        metrics.chatTruncated("some-unknown-channel", true);            // bounded: counted as "other"

        assertThat(registry.find(CodeSentinelMetrics.CHAT_TRUNCATED).tag("channel", "sync").tag("outcome", "partial")
                .counter().count()).isEqualTo(1);
        assertThat(registry.find(CodeSentinelMetrics.CHAT_TRUNCATED).tag("channel", "stream").tag("outcome", "empty")
                .counter().count()).isEqualTo(2);
        assertThat(registry.find(CodeSentinelMetrics.CHAT_TRUNCATED).tag("channel", "other").counter().count())
                .isEqualTo(1);
        assertThat(registry.find(CodeSentinelMetrics.CHAT_TRUNCATED).counters())
                .allSatisfy(c -> assertThat(c.getId().getTags()).extracting(t -> t.getKey())
                        .containsExactlyInAnyOrder("channel", "outcome"));
    }

    // ------------------------------------------------------------------ cost arithmetic

    @Test
    void costIsInputAndOutputTokensTimesTheirPricesPerMillion() {
        metrics.llmUsage(7L, "gpt-5.4-mini", new DefaultUsage(1000, 200), CodeSentinelMetrics.OP_CHAT);

        // 1000 x 0.75 + 200 x 4.50 = 1650 per million
        assertThat(cost("gpt-5.4-mini", "7")).isCloseTo(0.00165, within(1e-12));
        assertThat(tokens("gpt-5.4-mini", "input", "chat")).isEqualTo(1000);
        assertThat(tokens("gpt-5.4-mini", "output", "chat")).isEqualTo(200);
    }

    @Test
    void theDatedModelIdIsMappedToItsPricedAlias() {
        metrics.llmUsage(7L, "gpt-5.4-mini-2026-03-17", new DefaultUsage(1_000_000, 0), CodeSentinelMetrics.OP_REVIEW);

        assertThat(cost("gpt-5.4-mini", "7")).isCloseTo(0.75, within(1e-12));
        assertThat(registry.find(CodeSentinelMetrics.LLM_COST).tag("model", "gpt-5.4-mini-2026-03-17").counter()).isNull();
    }

    @Test
    void cachedPromptTokensUseTheCachedPriceWhenReported() {
        // 1000 prompt tokens of which 400 cached, 100 output
        metrics.llmUsage(7L, "gpt-5.4-nano", new DefaultUsage(1000, 100, 1100, null, 400L, null), CodeSentinelMetrics.OP_CHAT);

        double expected = (600 * 0.20 + 400 * 0.02 + 100 * 1.25) / 1_000_000;
        assertThat(cost("gpt-5.4-nano", "7")).isCloseTo(expected, within(1e-15));
    }

    @Test
    void embeddingsAreInputOnly() {
        metrics.llmUsage(7L, "text-embedding-3-small", new DefaultUsage(12, 0), CodeSentinelMetrics.OP_EMBEDDING);

        assertThat(cost("text-embedding-3-small", "7")).isCloseTo(12 * 0.02 / 1_000_000, within(1e-15));
        assertThat(tokens("text-embedding-3-small", "input", "embedding")).isEqualTo(12);
        assertThat(registry.find(CodeSentinelMetrics.LLM_TOKENS).tag("type", "output").counter()).isNull();
    }

    @Test
    void costsAccumulatePerUser() {
        metrics.llmUsage(7L, "gpt-5.4-mini", new DefaultUsage(1_000_000, 0), CodeSentinelMetrics.OP_CHAT);
        metrics.llmUsage(7L, "gpt-5.4-mini", new DefaultUsage(1_000_000, 0), CodeSentinelMetrics.OP_CHAT);
        metrics.llmUsage(8L, "gpt-5.4-mini", new DefaultUsage(0, 1_000_000), CodeSentinelMetrics.OP_CHAT);

        assertThat(cost("gpt-5.4-mini", "7")).isCloseTo(1.50, within(1e-12));
        assertThat(cost("gpt-5.4-mini", "8")).isCloseTo(4.50, within(1e-12));
    }

    // ------------------------------------------------------------------ missing or partial usage

    @Test
    void aTotalOnlyReportIsCountedAsTotalWithoutCost() {
        metrics.llmUsage(7L, "gpt-5.4-mini", new DefaultUsage(null, null, 500), CodeSentinelMetrics.OP_CHAT);

        assertThat(tokens("gpt-5.4-mini", "total", "chat")).isEqualTo(500);
        assertThat(registry.find(CodeSentinelMetrics.LLM_COST).counter()).isNull();
        assertThat(tokens("gpt-5.4-mini", "input", "chat")).isZero();
    }

    @Test
    void noUsageRecordsNothingAndNeverInventsTokens() {
        metrics.llmUsage(7L, "gpt-5.4-mini", (org.springframework.ai.chat.metadata.Usage) null, CodeSentinelMetrics.OP_CHAT);
        metrics.llmUsage(7L, "gpt-5.4-mini", new EmptyUsage(), CodeSentinelMetrics.OP_CHAT);
        metrics.llmUsage(7L, "gpt-5.4-mini", new DefaultUsage(0, 0, 0), CodeSentinelMetrics.OP_CHAT);

        assertThat(registry.find(CodeSentinelMetrics.LLM_TOKENS).counters()).isEmpty();
        assertThat(registry.find(CodeSentinelMetrics.LLM_COST).counters()).isEmpty();
    }

    @Test
    void anUnknownModelCountsTokensAsOtherAndRecordsNoCost() {
        metrics.llmUsage(7L, "some-future-model-2027-01-01", new DefaultUsage(100, 10), CodeSentinelMetrics.OP_CHAT);
        metrics.llmUsage(7L, null, new DefaultUsage(100, 10), CodeSentinelMetrics.OP_CHAT);

        assertThat(tokens("other", "input", "chat")).isEqualTo(100);
        assertThat(tokens("unknown", "input", "chat")).isEqualTo(100);
        assertThat(registry.find(CodeSentinelMetrics.LLM_COST).counters()).isEmpty();
    }

    @Test
    void theExplicitTokenOverloadRejectsNegativeAndEmptyCounts() {
        metrics.llmUsage(7L, "gpt-5.4-mini", -1, 10, CodeSentinelMetrics.OP_CHAT);
        metrics.llmUsage(7L, "gpt-5.4-mini", 0, 0, CodeSentinelMetrics.OP_CHAT);
        assertThat(registry.find(CodeSentinelMetrics.LLM_TOKENS).counters()).isEmpty();

        metrics.llmUsage(7L, "gpt-5.4-mini", 1_000_000, 0, CodeSentinelMetrics.OP_CHAT);
        assertThat(cost("gpt-5.4-mini", "7")).isCloseTo(0.75, within(1e-12));
    }

    // ------------------------------------------------------------------ tag normalization

    @Test
    void answeredByAndChannelAreNormalizedToKnownValues() {
        metrics.chatAnswered("semantic_cache", CodeSentinelMetrics.CHANNEL_STREAM);
        metrics.chatAnswered("symbol_index", CodeSentinelMetrics.CHANNEL_SYNC);
        metrics.chatAnswered("not_found_gate", CodeSentinelMetrics.CHANNEL_SYNC);
        metrics.chatAnswered("something new", "websocket");
        metrics.chatAnswered(null, null);

        assertThat(registry.find(CodeSentinelMetrics.CHAT_ANSWERS).tag("answered_by", "semantic_cache")
                .tag("channel", "stream").counter().count()).isEqualTo(1);
        assertThat(registry.find(CodeSentinelMetrics.CHAT_ANSWERS).tag("answered_by", "symbol_index").counter().count())
                .isEqualTo(1);
        assertThat(registry.find(CodeSentinelMetrics.CHAT_ANSWERS).tag("answered_by", "not_found_gate").counter().count())
                .isEqualTo(1);
        assertThat(registry.find(CodeSentinelMetrics.CHAT_ANSWERS).tag("answered_by", "other").tag("channel", "other")
                .counter().count()).isEqualTo(2);
    }

    @Test
    void operationAndUserIdAreNormalized() {
        metrics.llmUsage(null, "gpt-5.4-mini", new DefaultUsage(1_000_000, 0), "free text operation");
        metrics.llmUsage(-3L, "gpt-5.4-mini", new DefaultUsage(1_000_000, 0), CodeSentinelMetrics.OP_CHAT);

        assertThat(tokens("gpt-5.4-mini", "input", "other")).isEqualTo(1_000_000);
        assertThat(cost("gpt-5.4-mini", "unknown")).isCloseTo(1.50, within(1e-12));
    }

    @Test
    void mcpToolsAndOutcomesAreNormalizedAndTimedWithAHistogram() {
        metrics.mcpToolCall("searchCode", CodeSentinelMetrics.OUTCOME_OK, Duration.ofMillis(40));
        metrics.mcpToolCall("deleteRepo", "weird", Duration.ofMillis(5));
        metrics.mcpToolCall("listRepos", CodeSentinelMetrics.OUTCOME_DENIED, null);

        Timer ok = registry.find(CodeSentinelMetrics.MCP_TOOL).tag("tool", "searchCode").tag("outcome", "ok").timer();
        assertThat(ok.count()).isEqualTo(1);
        assertThat(ok.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS)).isEqualTo(40);
        assertThat(registry.find(CodeSentinelMetrics.MCP_TOOL).tag("tool", "other").tag("outcome", "error").timer().count())
                .isEqualTo(1);
        assertThat(registry.find(CodeSentinelMetrics.MCP_TOOL).tag("tool", "listRepos").tag("outcome", "denied").timer()
                .count()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ user tag cap

    @Test
    void usersBeyondTheCapAreReportedAsOther() {
        newMetrics(2);
        metrics.llmUsage(1L, "gpt-5.4-mini", new DefaultUsage(1_000_000, 0), CodeSentinelMetrics.OP_CHAT);
        metrics.llmUsage(2L, "gpt-5.4-mini", new DefaultUsage(1_000_000, 0), CodeSentinelMetrics.OP_CHAT);
        metrics.llmUsage(3L, "gpt-5.4-mini", new DefaultUsage(1_000_000, 0), CodeSentinelMetrics.OP_CHAT);
        metrics.llmUsage(4L, "gpt-5.4-mini", new DefaultUsage(1_000_000, 0), CodeSentinelMetrics.OP_CHAT);
        metrics.llmUsage(1L, "gpt-5.4-mini", new DefaultUsage(1_000_000, 0), CodeSentinelMetrics.OP_CHAT);

        assertThat(cost("gpt-5.4-mini", "1")).isCloseTo(1.50, within(1e-12));   // admitted users keep their series
        assertThat(cost("gpt-5.4-mini", "2")).isCloseTo(0.75, within(1e-12));
        assertThat(cost("gpt-5.4-mini", "other")).isCloseTo(1.50, within(1e-12)); // users 3 and 4, merged
        assertThat(registry.find(CodeSentinelMetrics.LLM_COST).tag("user", "3").counter()).isNull();
        assertThat(registry.find(CodeSentinelMetrics.LLM_COST).counters()).hasSize(3);
    }

    @Test
    void theLimiterIgnoresMetersWithoutAUserTagAndOtherApplications() {
        UserTagLimiter limiter = new UserTagLimiter(1);
        SimpleMeterRegistry r = new SimpleMeterRegistry();
        r.config().meterFilter(limiter);
        r.counter("http.server.requests.custom", "user", "42").increment();   // not a codesentinel.* meter
        r.counter("codesentinel.chat.answers", "answered_by", "llm").increment();  // no user tag
        r.counter("codesentinel.llm.cost.usd", "user", "unknown").increment();     // never counted

        assertThat(limiter.admittedCount()).isZero();
        assertThat(r.find("http.server.requests.custom").tag("user", "42").counter()).isNotNull();
    }

    // ------------------------------------------------------------------ safety

    @Test
    void theNoopInstanceAcceptsEverythingWithoutFailing() {
        assertThatCode(() -> {
            CodeSentinelMetrics.NOOP.chatAnswered("llm", "sync");
            CodeSentinelMetrics.NOOP.llmUsage(1L, "gpt-5.4-mini", new DefaultUsage(1, 1), "chat");
            CodeSentinelMetrics.NOOP.mcpToolCall("searchCode", "ok", Duration.ofMillis(1));
        }).doesNotThrowAnyException();
    }

    @Test
    void propertiesRejectInvalidValuesAndHideThePassword() {
        assertThatThrownBy(() -> new ObservabilityProperties(0, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ObservabilityProperties(null, null, null, "short"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ObservabilityProperties(null, Map.of("m", MINI), Map.of("m-2026", "missing"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ObservabilityProperties.ModelPrice(-1.0, null, 1.0))
                .isInstanceOf(IllegalArgumentException.class);

        ObservabilityProperties p = new ObservabilityProperties(null, null, null, "a-long-enough-test-password");
        assertThat(p.scrapeEnabled()).isTrue();
        assertThat(p.toString()).doesNotContain("a-long-enough-test-password");
        assertThat(ObservabilityProperties.defaults().scrapeEnabled()).isFalse();
        assertThat(ObservabilityProperties.defaults().maxUserTagValues()).isEqualTo(100);
    }
}
