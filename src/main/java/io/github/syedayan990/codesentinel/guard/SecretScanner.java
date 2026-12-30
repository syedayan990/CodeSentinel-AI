package io.github.syedayan990.codesentinel.guard;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds and masks credentials in text. Masking keeps a short, non-secret prefix so the reader still knows
 * WHAT was there ({@code sk-****}, {@code ghp_****}, {@code password = "****"}), never the value.
 *
 * <p>Rules cover:
 * <ul>
 *   <li>Known token formats (GitHub, OpenAI, AWS, Google, Slack, Stripe and JWT);</li>
 *   <li>Credentials inside URLs;</li>
 *   <li>PEM and PGP private-key blocks;</li>
 *   <li>Properties, YAML and .env secret assignments;</li>
 *   <li>Quoted and unquoted secret assignments in code and configuration files.</li>
 * </ul>
 *
 * <p>Single-line assignment rules never cross a line break. Private-key masking preserves line count and
 * CRLF/LF line endings.
 */
public final class SecretScanner {

    public static final String MASK = "****";

    private record Rule(Pattern pattern, int keepGroup) {
    }

    /**
     * Group {@code keepGroup} (a non-secret prefix) is kept; the rest becomes {@link #MASK}.
     */
    private static final List<Rule> TOKEN_RULES = List.of(
            new Rule(Pattern.compile("\\b(gh[pousr]_)[A-Za-z0-9]{20,255}\\b"), 1),
            new Rule(Pattern.compile("\\b(github_pat_)[A-Za-z0-9_]{20,255}"), 1),
            new Rule(Pattern.compile("\\b(sk-(?:proj-|svcacct-|admin-)?)[A-Za-z0-9_\\-]{16,}"), 1),
            new Rule(Pattern.compile("\\b((?:sk|rk)_(?:live|test)_)[A-Za-z0-9]{16,}"), 1),
            new Rule(Pattern.compile("\\b((?:AKIA|ASIA))[0-9A-Z]{16}\\b"), 1),
            new Rule(Pattern.compile("\\b(AIza)[0-9A-Za-z_\\-]{35}"), 1),
            new Rule(Pattern.compile("\\b(xox[baprs]-)[A-Za-z0-9-]{10,}"), 1),
            new Rule(Pattern.compile(
                    "\\b(eyJ)[A-Za-z0-9_-]{8,}\\.eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}"), 1),

            // scheme://user:PASSWORD@host
            new Rule(Pattern.compile(
                    "\\b([a-zA-Z][a-zA-Z0-9+.-]{1,20}://[^\\s:/@]{1,64}:)[^\\s@/]{1,128}(?=@)"), 1)
    );

    private static final String SECRET_NAME =
            "[A-Za-z0-9_.-]*(?:password|passwd|pwd|secret|api[_-]?key|apikey|access[_-]?key|private[_-]?key"
                    + "|client[_-]?secret|auth[_-]?token|access[_-]?token|bearer|token)[A-Za-z0-9_.-]*";

    /**
     * name = "literal" or name = 'literal'.
     * <p>
     * Supports spaces and escaped characters inside quoted values.
     * The closing quote must match the opening quote.
     */
    private static final Pattern QUOTED_ASSIGNMENT = Pattern.compile(
            "(?i)(\\b" + SECRET_NAME + "\\b[\"']?\\s*[:=]\\s*)([\"'])"
                    + "((?:\\\\.|(?!\\2)[^\\r\\n]){8,}?)\\2"
    );

    /**
     * name = token (unquoted, 16+ characters of a token alphabet).
     * The value must contain at least one digit and one letter.
     */
    private static final Pattern BARE_ASSIGNMENT = Pattern.compile(
            "(?i)(\\b" + SECRET_NAME + "\\b\\s*[:=]\\s*)([A-Za-z0-9_\\-+/=]{16,})"
                    + "(?![A-Za-z0-9_\\-+/=(.])"
    );

    /**
     * A whole properties / YAML / .env line whose name says secret and whose value is
     * one unquoted token of 8+ characters.
     * <p>
     * Supports optional "export" and preserves CRLF line endings.
     */
    private static final Pattern LINE_ASSIGNMENT = Pattern.compile(
            "(?im)^([ \\t]*(?:export[ \\t]+)?" + SECRET_NAME
                    + "[ \\t]*[:=][ \\t]*)([^\\s'\"#();]{8,})([ \\t]*\\r?)$"
    );

    /**
     * Matches PEM private keys and PGP private-key blocks.
     * <p>
     * The closing marker must match the opening key type.
     * If the END marker is missing, the remainder of the text is masked.
     */
    private static final Pattern PEM = Pattern.compile(
            "-----BEGIN (PGP PRIVATE KEY BLOCK|[A-Z0-9 ]*PRIVATE KEY)-----"
                    + "[\\s\\S]*?(?:-----END \\1-----|\\z)"
    );

    private SecretScanner() {
    }

    /**
     * Masked text and how many secrets were masked.
     */
    public record Result(String text, int masked) {
    }

    public static boolean containsSecret(String text) {
        return text != null && scan(text).masked() > 0;
    }

    public static String mask(String text) {
        return text == null ? null : scan(text).text();
    }

    /**
     * Scans text and masks detected secrets.
     */
    public static Result scan(String text) {
        if (text == null || text.isEmpty()) {
            return new Result(text, 0);
        }

        int[] count = {0};

        // 1. PEM and PGP private-key blocks.
        String s = replace(PEM, text, m -> {
            count[0]++;
            return maskPemKeepingLines(m.group(0));
        });

        // 2. Known token formats.
        for (Rule rule : TOKEN_RULES) {
            s = replace(rule.pattern(), s, m -> {
                count[0]++;
                return m.group(rule.keepGroup()) + MASK;
            });
        }

        // 3. Quoted secret assignments.
        s = replace(QUOTED_ASSIGNMENT, s, m -> {
            String value = m.group(3);

            if (placeholder(value) || value.contains(MASK)) {
                return m.group(0);
            }

            count[0]++;
            return m.group(1) + m.group(2) + MASK + m.group(2);
        });

        // 4. Properties, YAML and .env assignments.
        s = replace(LINE_ASSIGNMENT, s, m -> {
            String value = m.group(2);

            if (placeholder(value) || value.contains(MASK)) {
                return m.group(0);
            }

            count[0]++;
            return m.group(1) + MASK + m.group(3);
        });

        // 5. Unquoted secret assignments in code/configuration.
        s = replace(BARE_ASSIGNMENT, s, m -> {
            String value = m.group(2);

            if (placeholder(value)
                    || value.contains(MASK)
                    || !value.matches(".*[0-9].*")
                    || !value.matches(".*[A-Za-z].*")) {
                return m.group(0);
            }

            count[0]++;
            return m.group(1) + MASK;
        });

        return new Result(s, count[0]);
    }

    /**
     * BEGIN/END lines stay visible, every line of key material becomes {@link #MASK}.
     * <p>
     * Preserves the number of lines and original LF/CRLF line endings.
     * Also prevents content placed before an END marker on the same line from leaking.
     */
    static String maskPemKeepingLines(String block) {
        String[] lines = block.split("\n", -1);
        StringBuilder out = new StringBuilder(block.length());

        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                out.append('\n');
            }

            String line = lines[i];
            boolean carriageReturn = line.endsWith("\r");
            String content = carriageReturn
                    ? line.substring(0, line.length() - 1)
                    : line;

            int begin = content.indexOf("-----BEGIN ");

            if (begin >= 0) {
                int headerEnd = content.indexOf(
                        "-----", begin + "-----BEGIN ".length());

                if (headerEnd < 0) {
                    out.append(MASK);
                } else {
                    // Preserve the BEGIN marker.
                    out.append(content, 0, headerEnd + 5);

                    // Handle a BEGIN and END marker on the same line.
                    int end = content.indexOf("-----END ", headerEnd + 5);

                    if (end >= 0) {
                        if (end > headerEnd + 5) {
                            out.append(MASK);
                        }

                        int footerEnd = content.indexOf(
                                "-----", end + "-----END ".length());

                        if (footerEnd >= 0) {
                            out.append(content, end, footerEnd + 5);
                        }
                    }
                }
            } else {
                int end = content.indexOf("-----END ");

                if (end >= 0) {
                    int footerEnd = content.indexOf(
                            "-----", end + "-----END ".length());

                    if (footerEnd >= 0) {
                        // Preserve indentation and END marker, not any key material before it.
                        int prefixEnd = leadingWhitespaceLength(content);

                        out.append(content, 0, prefixEnd);
                        out.append(content, end, footerEnd + 5);
                    } else {
                        out.append(MASK);
                    }
                } else if (content.isBlank()) {
                    out.append(content);
                } else {
                    out.append(MASK);
                }
            }

            if (carriageReturn) {
                out.append('\r');
            }
        }

        return out.toString();
    }

    private static int leadingWhitespaceLength(String text) {
        int i = 0;

        while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
            i++;
        }

        return i;
    }

    private static boolean placeholder(String value) {
        return value.startsWith("${")
                || value.startsWith("<")
                || value.startsWith("{{")
                || value.startsWith("%")
                || value.equalsIgnoreCase("changeme")
                || value.chars().allMatch(c -> c == '*' || c == 'x' || c == 'X');
    }

    private interface Replacer {
        String apply(Matcher matcher);
    }

    private static String replace(Pattern pattern, String text, Replacer replacer) {
        Matcher matcher = pattern.matcher(text);

        if (!matcher.find()) {
            return text;
        }

        StringBuilder out = new StringBuilder(text.length());
        int last = 0;

        do {
            out.append(text, last, matcher.start())
                    .append(replacer.apply(matcher));

            last = matcher.end();

        } while (matcher.find());

        return out.append(text, last, text.length()).toString();
    }
}