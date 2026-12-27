package in.CodeSentinel.CodeSentinel_AI.rag;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Turns a streamed model answer into text that is safe to show progressively.
 *
 * <p>Guarantees, for any way the model output is split into chunks:
 * <ol>
 *   <li>Everything emitted is a prefix of the final 5A answer, i.e.
 *       {@code CitationExtractor.sanitize(raw.trim(), maxId)}; emitted text is never
 *       retracted.</li>
 *   <li>Nothing is emitted while the text could still be the not-found token
 *       {@code NOT_FOUND_IN_REPO} (Phase I: only that, no longer "until the first valid citation"). An answer
 *       that still ends as not found after text was shown (no valid citation and the token inside it, or only the
 *       gap line) is a {@link #retracted() retraction}: the done event carries the not-found answer and the client
 *       replaces the shown text.</li>
 *   <li>A surrogate pair is never split between emissions.</li>
 * </ol>
 *
 * <p>How: the gate keeps the leading-trimmed text (matching {@code extractText}'s
 * {@code trim()}) and computes a <em>stable cut</em> - the longest prefix whose
 * code/prose classification and citation markers cannot change, whatever text
 * follows. It emits the new part of the unchanged {@link CitationExtractor#sanitize}
 * applied to that prefix. Nothing is emitted until the letters of the stable prefix can no longer spell the
 * not-found token (so an exact-token answer never shows). Phase I removed the earlier "until the first valid
 * citation" hold, which delayed every answer by its first sentence.
 *
 * <p>Stable-cut rules (consistent with {@link MarkdownCode}'s CODE pattern):
 * <ul>
 *   <li>Complete lines (ending in \n or \r) are stable.</li>
 *   <li>Inside an unclosed fence, the whole current line is stable (it is code
 *       whether it later closes the fence or not).</li>
 *   <li>A line that opens a tilde fence is code from its start.</li>
 *   <li>Otherwise the line is cut before the first backtick run whose closing run
 *       is not yet determined (this also holds back a line that may still become
 *       a backtick fence opener), and before a trailing, possibly unfinished
 *       citation group such as {@code [1} or {@code [1, }. A line that is still
 *       only indentation and fence characters contains no citation markers, so
 *       emitting it early cannot change the final answer.</li>
 *   <li>Once a line terminator that {@code \R} or {@code ^} treats specially
 *       (VT, FF, NEL, LS, PS) has been received, progressive emission stops and the
 *       rest is released by {@link #finish}.</li>
 * </ul>
 *
 * <p>One instance per stream; not thread-safe.
 */
final class StreamingTextGate {

    private static final String NOT_FOUND_LETTERS = letters(PromptBuilder.NOT_FOUND_TOKEN);

    /** Private-use character used to probe whether a position is inside an open fence. */
    private static final char FENCE_PROBE = '\uE000';

    private static final Pattern TILDE_FENCE_OPENER = Pattern.compile("[ \\t]{0,3}~{3,}");

    /** A citation group that may still be completed: "[", "[1", "[1, 2", "[3 ,". */
    private static final Pattern PENDING_GROUP = Pattern.compile("\\[[\\d \\t,]*$");

    private final CitationExtractor citations;
    private final int maxId;

    private final StringBuilder raw = new StringBuilder();
    private final StringBuilder text = new StringBuilder();
    private boolean leading = true;
    private boolean sawText;

    private String emitted = "";
    private int lastCut = -1;
    private boolean committed;
    private boolean progressive = true;
    private boolean consistent = true;
    private boolean finished;
    private boolean retracted;

    StreamingTextGate(CitationExtractor citations, int maxId) {
        this.citations = citations;
        this.maxId = maxId;
    }

    /**
     * Adds a chunk of model output and returns the text that may now be shown
     * (possibly empty). {@code null} chunks are ignored.
     */
    String accept(String chunk) {

        if (finished) {
            throw new IllegalStateException("Gate already finished.");
        }
        if (chunk == null) {
            return "";
        }

        sawText = true;
        raw.append(chunk);

        for (int i = 0; i < chunk.length(); i++) {
            char c = chunk.charAt(i);
            if (leading && c <= ' ') {
                continue;               // same rule as String.trim()
            }
            leading = false;
            text.append(c);
            if (isSpecialLineTerminator(c)) {
                progressive = false;
            }
        }

        if (!progressive) {
            return "";
        }

        int cut = stableCut(text);
        if (cut <= lastCut) {
            return "";
        }
        lastCut = cut;

        String prefix = text.substring(0, cut);

        if (!committed) {
            if (NOT_FOUND_LETTERS.startsWith(letters(prefix))) {
                return "";
            }
            committed = true;
        }

        String out = citations.sanitize(prefix, maxId);
        if (!out.startsWith(emitted)) {
            // Must never happen; stop streaming and let the final answer correct the client.
            consistent = false;
            progressive = false;
            return "";
        }

        String delta = out.substring(emitted.length());
        emitted = out;
        return delta;
    }

    /**
     * Ends the stream and returns the text still to be shown.
     *
     * @param found       the final 5A result (from {@code finalizeAnswer})
     * @param finalAnswer the final sanitized 5A answer (ignored when not found)
     */
    String finish(boolean found, String finalAnswer) {

        if (finished) {
            throw new IllegalStateException("Gate already finished.");
        }
        finished = true;

        if (!found) {
            // Phase I: text was shown, then the answer ended as not found: an expected retraction, not a bug.
            retracted = !emitted.isEmpty();
            return "";
        }

        String target = finalAnswer == null ? "" : finalAnswer;
        if (!consistent || !target.startsWith(emitted)) {
            consistent = false;
            return "";
        }

        String rest = target.substring(emitted.length());
        emitted = target;
        return rest;
    }

    /** All model output received so far, unmodified. */
    String rawText() {
        return raw.toString();
    }

    /** True once any non-null chunk was received (an empty chunk counts). */
    boolean sawText() {
        return sawText;
    }

    /** True when text was shown but the final answer is not found (the done event replaces it). */
    boolean retracted() {
        return retracted;
    }

    boolean committed() {
        return committed;
    }

    /** False if emitted text could not be reconciled with the final answer (a bug signal). */
    boolean consistent() {
        return consistent;
    }

    String emitted() {
        return emitted;
    }

    // ---- stable cut ------------------------------------------------------------------

    static int stableCut(CharSequence t) {

        int n = t.length();
        int lineStart = lastLineStart(t);

        int cut;
        if (insideOpenFence(t, lineStart)) {
            cut = n;
        } else {
            String line = t.subSequence(lineStart, n).toString();
            if (TILDE_FENCE_OPENER.matcher(line).lookingAt()) {
                cut = n;
            } else {
                int hold = inlineHold(line);
                hold = pendingGroupHold(line, hold);
                cut = lineStart + hold;
            }
        }

        if (cut > 0 && Character.isHighSurrogate(t.charAt(cut - 1))) {
            cut--;
        }
        return cut;
    }

    /** Index just after the last \n or \r (0 if none). */
    private static int lastLineStart(CharSequence t) {
        for (int i = t.length() - 1; i >= 0; i--) {
            char c = t.charAt(i);
            if (c == '\n' || c == '\r') {
                return i + 1;
            }
        }
        return 0;
    }

    /**
     * True if the text before {@code lineStart} ends inside an unclosed fenced block.
     * Uses MarkdownCode itself: a probe character placed on a new line is inside code
     * only if an earlier fence is still open.
     */
    private static boolean insideOpenFence(CharSequence t, int lineStart) {
        if (lineStart == 0) {
            return false;
        }
        String probe = String.valueOf(FENCE_PROBE);
        String mapped = MarkdownCode.mapProse(
                t.subSequence(0, lineStart) + probe,
                prose -> prose.replace(probe, "")
        );
        return mapped.endsWith(probe);
    }

    /**
     * Start of the first backtick run on this (incomplete, prose) line whose
     * inline-code status is not yet determined; the line length if none.
     */
    private static int inlineHold(String line) {

        int n = line.length();
        int i = 0;

        while (true) {
            int open = line.indexOf('`', i);
            if (open < 0) {
                return n;
            }
            int k = runLength(line, open);
            if (open + k == n) {
                return open;            // run may still grow
            }

            int j = open + k;
            int close = -1;
            while (true) {
                int s = line.indexOf('`', j);
                if (s < 0) {
                    break;              // a closing run may still arrive
                }
                int m = runLength(line, s);
                if (s + m == n) {
                    break;              // trailing run may still grow
                }
                if (m == k) {
                    close = s + m;
                    break;
                }
                j = s + m;
            }

            if (close < 0) {
                return open;
            }
            i = close;
        }
    }

    private static int runLength(String s, int from) {
        int i = from;
        while (i < s.length() && s.charAt(i) == '`') {
            i++;
        }
        return i - from;
    }

    /** Start of a trailing, possibly unfinished citation group before {@code limit}; else {@code limit}. */
    private static int pendingGroupHold(String line, int limit) {
        var m = PENDING_GROUP.matcher(line.substring(0, limit));
        return m.find() ? m.start() : limit;
    }

    private static boolean isSpecialLineTerminator(char c) {
        return c == '\u000B' || c == '\f' || c == '\u0085' || c == '\u2028' || c == '\u2029';
    }

    static String letters(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        s.codePoints()
                .filter(Character::isLetter)
                .map(cp -> Character.toLowerCase(cp))
                .forEach(sb::appendCodePoint);
        return sb.toString().toLowerCase(Locale.ROOT);
    }
}
