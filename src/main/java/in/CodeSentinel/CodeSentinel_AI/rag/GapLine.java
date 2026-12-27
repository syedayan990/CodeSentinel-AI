package in.CodeSentinel.CodeSentinel_AI.rag;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The one uncited line the answer policy allows (answer-policy fix, issue 1): a final line starting with
 * {@link PromptBuilder#GAP_MARKER} ("Not shown in the indexed code:") that says what part of the question the
 * excerpts do not show. Shared by {@link GroundingVerifier} (exempt from the citation rule, light identifier check)
 * and {@link RagService#isNotFound} (an answer that is only this line is a refusal), so they cannot disagree.
 *
 * <p>Recognised in prose only (never inside fenced code), with optional list, quote or emphasis decoration before the
 * marker: {@code - Not shown...}, {@code > Not shown...}, {@code **Not shown in the indexed code:** ...}.
 */
final class GapLine {

    /** Optional Markdown decoration before the marker. */
    private static final Pattern DECORATION = Pattern.compile("^(?:[-*+>]\\s+|\\d+[.)]\\s+|[*_]{1,3})*");

    private GapLine() {
    }

    /** True when this single line (of prose) is a gap line. */
    static boolean isGapLine(String line) {
        if (line == null) {
            return false;
        }
        String s = DECORATION.matcher(line.strip()).replaceFirst("");
        return s.startsWith(PromptBuilder.GAP_MARKER);
    }

    /** The gap lines of the prose of {@code answer} (outside fenced code), in order. */
    static List<String> gapLines(String answer) {
        List<String> out = new ArrayList<>();
        if (answer == null) {
            return out;
        }
        for (String line : MarkdownCode.withoutFencedBlocks(answer).split("\\R")) {
            if (isGapLine(line)) {
                out.add(line.strip());
            }
        }
        return out;
    }

    /**
     * {@code answer} with its gap lines removed as whole lines (inline code inside a gap line goes with it); a line
     * inside fenced code is never removed, because only prose gap lines (from {@link #gapLines}) are matched.
     */
    static String withoutGapLines(String answer) {
        if (answer == null) {
            return "";
        }
        List<String> gaps = gapLines(answer);
        if (gaps.isEmpty()) {
            return answer;
        }
        StringBuilder sb = new StringBuilder(answer.length());
        int next = 0;
        for (String line : answer.split("(?<=\\n)", -1)) {
            if (next < gaps.size() && line.strip().equals(gaps.get(next))) {
                next++;
                continue;
            }
            sb.append(line);
        }
        return sb.toString();
    }
}
