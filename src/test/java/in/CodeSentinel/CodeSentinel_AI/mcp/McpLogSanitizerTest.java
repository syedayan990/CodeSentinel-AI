package in.CodeSentinel.CodeSentinel_AI.mcp;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.core.spi.FilterReply;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Part 12: {@link McpLogSanitizer.Filter} decisions, with loggers from a private Logback context (the application's
 * logging configuration is not touched). Pure unit test.
 */
class McpLogSanitizerTest {

    private final LoggerContext context = new LoggerContext();
    private final McpLogSanitizer.Filter filter = new McpLogSanitizer.Filter();

    private Logger logger(String name) {
        return context.getLogger(name);
    }

    @Test
    void transportErrorsCarryingRequestFragmentsAreDenied() {
        String leaking = "Failed to deserialize message: Unrecognized token 'PetValidatorSecretQuery': was expecting";

        FilterReply reply = filter.decide(null, logger(McpLogSanitizer.TRANSPORT_LOGGER), Level.ERROR, leaking, null, null);

        assertThat(reply).isEqualTo(FilterReply.DENY);
        assertThat(McpLogSanitizer.transportCategory(leaking)).isEqualTo("Failed to deserialize message")
                .doesNotContain("PetValidatorSecretQuery");
    }

    @Test
    void everyKnownTransportLineMapsToItsFixedCategoryOnly() {
        for (String category : McpLogSanitizer.TRANSPORT_CATEGORIES) {
            assertThat(McpLogSanitizer.transportCategory(category + ": src/main/java/Secret.java")).isEqualTo(category);
        }
        assertThat(McpLogSanitizer.transportCategory("something else: token=abc")).isEqualTo("transport error");
    }

    @Test
    void handlerWarningsWithExceptionsAreDeniedAndReducedToMethodAndClass() {
        Object[] params = {"req-1", "tools/call", new IllegalArgumentException("cannot convert 'query: secret path'")};

        FilterReply reply = filter.decide(null, logger(McpLogSanitizer.HANDLER_LOGGER), Level.WARN,
                "Error handling request {} [{}]", params, null);

        assertThat(reply).isEqualTo(FilterReply.DENY);
        assertThat(McpLogSanitizer.safeMethod(params)).isEqualTo("tools/call");
        assertThat(McpLogSanitizer.errorType(params, null)).isEqualTo("IllegalArgumentException");
    }

    @Test
    void anUnusualMethodNameIsNotEchoed() {
        Object[] params = {"1", "tools/call; DROP query=secret value that is far too long to be a method name", null};
        assertThat(McpLogSanitizer.safeMethod(params)).isEqualTo("other");
        assertThat(McpLogSanitizer.errorType(new Object[0], null)).isEqualTo("unknown");
    }

    @Test
    void otherLoggersLevelsAndMessagesAreUntouched() {
        assertThat(filter.decide(null, logger("in.CodeSentinel.CodeSentinel_AI.rag.RagService"), Level.ERROR,
                "Failed to deserialize message: x", null, null)).isEqualTo(FilterReply.NEUTRAL);
        assertThat(filter.decide(null, logger(McpLogSanitizer.TRANSPORT_LOGGER), Level.INFO, "info line", null, null))
                .isEqualTo(FilterReply.NEUTRAL);
        assertThat(filter.decide(null, logger(McpLogSanitizer.TRANSPORT_LOGGER), Level.DEBUG, "debug", null, null))
                .isEqualTo(FilterReply.NEUTRAL);
        assertThat(filter.decide(null, logger(McpLogSanitizer.HANDLER_LOGGER), Level.WARN,
                "Missing handler for notification type: {}", new Object[]{"x"}, null)).isEqualTo(FilterReply.NEUTRAL);
    }
}
