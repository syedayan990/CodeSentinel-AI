package in.CodeSentinel.CodeSentinel_AI.mcp;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import org.slf4j.ILoggerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Part 12: keeps MCP request content out of the server log.
 *
 * <p>Two library log statements can carry fragments of an MCP request (tool arguments such as queries or paths) in an
 * exception message:
 * <ul>
 *   <li>{@value #TRANSPORT_LOGGER}: ERROR {@code "Failed to deserialize message: " + e.getMessage()} and three similar
 *       lines (request, notification, unexpected error);</li>
 *   <li>{@value #HANDLER_LOGGER}: WARN {@code "Error handling request {} [{}]"} with the full exception (for example
 *       when tool arguments cannot be converted).</li>
 * </ul>
 * A Logback {@link TurboFilter} denies exactly those events (by logger name and level) and logs a sanitized line
 * instead: the transport error category, or the JSON-RPC method and the exception CLASS. No message text, argument,
 * request id or stack trace is written. Every other logger and level passes unchanged. The HTTP responses those
 * library paths send are already generic and are not affected.
 *
 * <p>If the logging backend is not Logback, the filter cannot be installed: a warning says so (mitigation: set those
 * two loggers to OFF in {@code logging.level}).
 */
@Component
class McpLogSanitizer implements InitializingBean, DisposableBean {

    static final String TRANSPORT_LOGGER =
            "org.springframework.ai.mcp.server.webmvc.transport.WebMvcStatelessServerTransport";
    static final String HANDLER_LOGGER = "io.modelcontextprotocol.server.DefaultMcpStatelessServerHandler";

    /** The fixed prefixes of the transport's four error lines (text before ": " + exception message). */
    static final List<String> TRANSPORT_CATEGORIES = List.of("Failed to deserialize message",
            "Failed to handle request", "Failed to handle notification", "Unexpected error handling message");

    private static final Logger log = LoggerFactory.getLogger(McpLogSanitizer.class);
    private static final Pattern SAFE_METHOD = Pattern.compile("[a-z][a-zA-Z0-9/_-]{0,40}");

    private final Filter filter = new Filter();
    private LoggerContext context;

    @Override
    public void afterPropertiesSet() {
        ILoggerFactory factory = LoggerFactory.getILoggerFactory();
        if (factory instanceof LoggerContext ctx) {
            filter.setName("codesentinel-mcp-log-sanitizer");
            filter.setContext(ctx);
            filter.start();
            ctx.addTurboFilter(filter);
            context = ctx;
        } else {
            log.warn("MCP log sanitizer inactive: the logging backend is not Logback. MCP library error lines may "
                    + "contain request fragments; set logging.level for {} and {} to OFF.", TRANSPORT_LOGGER, HANDLER_LOGGER);
        }
    }

    @Override
    public void destroy() {
        if (context != null) {
            context.getTurboFilterList().remove(filter);
            filter.stop();
        }
    }

    /** Denies the two content-bearing library events and writes a sanitized replacement. */
    static final class Filter extends TurboFilter {

        @Override
        public FilterReply decide(Marker marker, ch.qos.logback.classic.Logger logger, Level level, String format,
                                  Object[] params, Throwable t) {
            if (logger == null || level == null || format == null || !level.isGreaterOrEqual(Level.WARN)) {
                return FilterReply.NEUTRAL;
            }
            String name = logger.getName();
            if (TRANSPORT_LOGGER.equals(name)) {
                log.error("MCP transport error: {} (details suppressed to keep request content out of the log)",
                        transportCategory(format));
                return FilterReply.DENY;
            }
            if (HANDLER_LOGGER.equals(name) && format.startsWith("Error handling request")) {
                log.warn("MCP request failed: method={} error={} (details suppressed to keep request content out of "
                        + "the log)", safeMethod(params), errorType(params, t));
                return FilterReply.DENY;
            }
            return FilterReply.NEUTRAL;
        }
    }

    /** The known fixed prefix of a transport error line, never the exception text after it. */
    static String transportCategory(String message) {
        for (String category : TRANSPORT_CATEGORIES) {
            if (message.startsWith(category)) {
                return category;
            }
        }
        return "transport error";
    }

    /** The JSON-RPC method (second log argument) if it looks like a method name, else "other". */
    static String safeMethod(Object[] params) {
        if (params != null && params.length > 1 && params[1] instanceof String m && SAFE_METHOD.matcher(m).matches()) {
            return m;
        }
        return "other";
    }

    /** The exception class name only (last log argument, or the explicit throwable). */
    static String errorType(Object[] params, Throwable t) {
        Throwable error = t;
        if (error == null && params != null && params.length > 0 && params[params.length - 1] instanceof Throwable th) {
            error = th;
        }
        return error == null ? "unknown" : error.getClass().getSimpleName();
    }
}
