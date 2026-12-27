package in.CodeSentinel.CodeSentinel_AI.mcp;

/**
 * Part 12: an expected MCP tool failure with a FIXED code and message that are safe to return to the client (never
 * built from user input, repository content or another exception's message). No stack trace is captured.
 */
final class McpToolException extends RuntimeException {

    private final String code;
    private final boolean denied;

    private McpToolException(String code, String safeMessage, boolean denied) {
        super(safeMessage, null, false, false);
        this.code = code;
        this.denied = denied;
    }

    /** The caller is not allowed or sent invalid input (metric outcome {@code denied}). */
    static McpToolException denied(String code, String safeMessage) {
        return new McpToolException(code, safeMessage, true);
    }

    /** The tool could not complete (metric outcome {@code error}). */
    static McpToolException error(String code, String safeMessage) {
        return new McpToolException(code, safeMessage, false);
    }

    String code() {
        return code;
    }

    String safeMessage() {
        return getMessage();
    }

    boolean denied() {
        return denied;
    }
}
