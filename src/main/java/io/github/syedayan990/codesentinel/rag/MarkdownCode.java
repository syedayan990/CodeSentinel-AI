package io.github.syedayan990.codesentinel.rag;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Locates Markdown code in model answers, following CommonMark rules closely
 * enough for citation handling and grounding checks:
 * <ul>
 *   <li>Fenced blocks open with 3+ backticks or tildes at the start of a line and
 *       close with a fence of the same character that is at least as long; an
 *       unclosed fence runs to the end of the text.</li>
 *   <li>Inline code spans are delimited by equal-length backtick runs on one line,
 *       so {@code ``a`b``} is a single span.</li>
 * </ul>
 */
final class MarkdownCode {

    private static final Pattern CODE = Pattern.compile(
            "(?m)^[ \\t]{0,3}(?<bt>`{3,})[^`\\r\\n]*(?:\\R[\\s\\S]*?)?(?:\\R[ \\t]{0,3}\\k<bt>`*[ \\t]*(?=\\R|\\z)|\\z)"
                    + "|(?m)^[ \\t]{0,3}(?<tl>~{3,})[^\\r\\n]*(?:\\R[\\s\\S]*?)?(?:\\R[ \\t]{0,3}\\k<tl>~*[ \\t]*(?=\\R|\\z)|\\z)"
                    + "|(?<!`)(?<ic>`+)(?!`)[^\\r\\n]*?(?<!`)\\k<ic>(?!`)"
    );

    private MarkdownCode() {
    }

    /** Applies {@code proseFn} to every non-code segment; code segments are copied unchanged. */
    static String mapProse(String text, UnaryOperator<String> proseFn) {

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

    /** Text with fenced blocks replaced by a newline; inline code spans are kept. */
    static String withoutFencedBlocks(String text) {

        StringBuilder out = new StringBuilder(text.length());
        Matcher code = CODE.matcher(text);
        int last = 0;

        while (code.find()) {
            out.append(text, last, code.start());
            out.append(isFenced(code) ? "\n" : code.group());
            last = code.end();
        }

        out.append(text.substring(last));
        return out.toString();
    }

    /** Text with every code segment (fenced and inline) replaced by a single space. */
    static String withoutCode(String text) {
        return CODE.matcher(text).replaceAll(" ");
    }

    /** Bodies of fenced code blocks (opening and closing fence lines removed). */
    static List<String> fencedBodies(String text) {

        List<String> bodies = new ArrayList<>();
        Matcher code = CODE.matcher(text);

        while (code.find()) {
            if (!isFenced(code)) {
                continue;
            }
            String[] lines = code.group().split("\\R", -1);
            int end = lines.length;
            if (end > 1 && lines[end - 1].strip().matches("`{3,}|~{3,}")) {
                end--;
            }
            StringBuilder body = new StringBuilder();
            for (int i = 1; i < end; i++) {
                body.append(lines[i]).append('\n');
            }
            bodies.add(body.toString());
        }

        return bodies;
    }

    /** Contents of inline code spans (backticks removed). */
    static List<String> inlineSpans(String text) {

        List<String> spans = new ArrayList<>();
        Matcher code = CODE.matcher(text);

        while (code.find()) {
            if (code.group("ic") != null) {
                String delim = code.group("ic");
                String g = code.group();
                spans.add(g.substring(delim.length(), g.length() - delim.length()).strip());
            }
        }

        return spans;
    }

    private static boolean isFenced(Matcher m) {
        return m.group("bt") != null || m.group("tl") != null;
    }
}
