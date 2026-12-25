package in.CodeSentinel.CodeSentinel_AI.rag.trace;

/**
 * Conservative upper bounds on provider input tokens, computed from the exact text sent.
 *
 * <p>OpenAI's tokenizers are byte-level BPE: every token encodes at least one byte of
 * UTF-8 input, so the token count of a text never exceeds its UTF-8 byte length. Chat
 * requests add message-framing tokens; {@link #CHAT_FRAMING_TOKENS} is a deliberately
 * generous allowance for two messages plus reply priming and any provider-side wrapper.
 * The bound is checked after every call against the reported usage; a violation stops
 * the evaluation (see BudgetGuard), so a wrong assumption cannot go unnoticed.
 *
 * <p>No allocation: bytes are counted char by char.
 */
public final class PromptBounds {

    /** Framing allowance for a system + user chat request. */
    public static final long CHAT_FRAMING_TOKENS = 256;

    /** Framing allowance for a single-input embedding request. */
    public static final long EMBEDDING_FRAMING_TOKENS = 16;

    private PromptBounds() {
    }

    public static long chatInputTokens(String system, String user) {
        return utf8Bytes(system) + utf8Bytes(user) + CHAT_FRAMING_TOKENS;
    }

    public static long embeddingInputTokens(String input) {
        return utf8Bytes(input) + EMBEDDING_FRAMING_TOKENS;
    }

    /** Exact UTF-8 encoded length (unpaired surrogates count as 3 bytes, as a replacement char would). */
    public static long utf8Bytes(CharSequence s) {
        if (s == null) {
            return 0;
        }
        long bytes = 0;
        int n = s.length();
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                bytes += 1;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(s.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }
}
