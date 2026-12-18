
package in.CodeSentinel.CodeSentinel_AI.rag;

import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds and cleans excerpt citations such as [1], [1, 2] or [1][3] in model answers.
 *
 * <p>Extraction and cleanup share one marker definition so they always agree on
 * what counts as a citation. Two kinds of text are never treated as citations:
 * <ul>
 *   <li>Code: fenced blocks (``` or ~~~, an unterminated fence runs to the end)
 *       and inline `code` spans are copied through byte-for-byte.</li>
 *   <li>Subscript expressions: a bracket attached to an identifier or to a
 *       closing bracket/paren/brace, e.g. arr[0], args[1], foo()[2], m[1][2].</li>
 * </ul>
 */
@Component
public class CitationExtractor {

    /**
     * A run of adjacent citation groups ("[1]", "[1, 2]", "[1][3]") that is not
     * attached to a preceding identifier character or closing ] ) }.
     */
    static final Pattern MARKER_RUN = Pattern.compile(
            "(?<![\\p{L}\\p{N}_\\])}])(?:\\[\\d+(?:[ \\t]*,[ \\t]*\\d+)*])+"
    );

    /** One bracket group inside a {@link #MARKER_RUN} match. */
    private static final Pattern GROUP = Pattern.compile(
            "\\[(\\d+(?:[ \\t]*,[ \\t]*\\d+)*)]"
    );

    /** Fenced code blocks (terminated or running to end of text) and single-line inline code spans. */
    private static final Pattern CODE = Pattern.compile(
            "```[\\s\\S]*?(?:```|\\z)|~~~[\\s\\S]*?(?:~~~|\\z)|`[^`\\r\\n]+`"
    );

    /**
     * Returns valid excerpt numbers (1..maxId) cited outside code,
     * in order of first appearance.
     */
    public List<Integer> extract(String answer, int maxId) {

        if (answer == null || maxId < 1) {
            return List.of();
        }

        Set<Integer> ids = new LinkedHashSet<>();

        forEachProseSegment(answer, prose -> {
            Matcher run = MARKER_RUN.matcher(prose);
            while (run.find()) {
                ids.addAll(validIds(run.group(), maxId));
            }
            return prose;
        });

        return List.copyOf(ids);
    }

    /**
     * Removes invalid excerpt numbers from citation markers outside code.
     * A marker left with no valid numbers is removed, and the blank it leaves
     * behind is collapsed to a single space. Code is never modified.
     */
    public String sanitize(String answer, int maxId) {

        if (answer == null) {
            return null;
        }

        return forEachProseSegment(answer, prose -> sanitizeProse(prose, maxId)).trim();
    }

    private static String sanitizeProse(String prose, int maxId) {

        Matcher run = MARKER_RUN.matcher(prose);
        StringBuilder out = new StringBuilder(prose.length());
        int pos = 0;

        while (run.find()) {

            out.append(prose, pos, run.start());

            String cleaned = cleanRun(run.group(), maxId);
            int next = run.end();

            // Removing a marker between two blanks would leave a double blank.
            if (cleaned.isEmpty() && endsWithBlank(out)) {
                while (next < prose.length() && isBlank(prose.charAt(next))) {
                    next++;
                }
            }

            out.append(cleaned);
            pos = next;
        }

        out.append(prose, pos, prose.length());
        return out.toString();
    }

    /** Rewrites each bracket group of a run, keeping only valid ids. */
    private static String cleanRun(String run, int maxId) {

        Matcher group = GROUP.matcher(run);
        StringBuilder out = new StringBuilder();

        while (group.find()) {
            List<Integer> ids = validIds(group.group(), maxId);
            if (!ids.isEmpty()) {
                out.append('[');
                for (int i = 0; i < ids.size(); i++) {
                    if (i > 0) {
                        out.append(", ");
                    }
                    out.append(ids.get(i));
                }
                out.append(']');
            }
        }

        return out.toString();
    }

    private static List<Integer> validIds(String markerText, int maxId) {

        Set<Integer> ids = new LinkedHashSet<>();
        Matcher group = GROUP.matcher(markerText);

        while (group.find()) {
            for (String part : group.group(1).split(",")) {
                try {
                    int id = Integer.parseInt(part.trim());
                    if (id >= 1 && id <= maxId) {
                        ids.add(id);
                    }
                } catch (NumberFormatException ignored) {
                    // Too large to be a valid excerpt number.
                }
            }
        }

        return List.copyOf(ids);
    }

    /** Applies {@code proseFn} to every non-code segment; code segments are copied unchanged. */
    private static String forEachProseSegment(String text, UnaryOperator<String> proseFn) {

        StringBuilder out = new StringBuilder(text.length());
        Matcher code = CODE.matcher(text);
        int last = 0;

        while (code.find()) {
            out.append(proseFn.apply(text.substring(last, code.start())));
            out.append(code.group());
            last = code.end();
        }

        out.append(proseFn.apply(text.substring(last)));
        return out.toString();
    }

    private static boolean endsWithBlank(CharSequence s) {
        return s.length() > 0 && isBlank(s.charAt(s.length() - 1));
    }

    private static boolean isBlank(char c) {
        return c == ' ' || c == '\t';
    }
}
