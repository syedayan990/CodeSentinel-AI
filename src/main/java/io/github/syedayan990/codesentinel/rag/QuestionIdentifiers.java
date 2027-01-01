package io.github.syedayan990.codesentinel.rag;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Code identifiers named in a user question, used for exact symbol lookup.
 *
 * <p>Purely syntactic and project-agnostic. Recognised:
 * <ul>
 *   <li>anything inside inline backticks;</li>
 *   <li>camelCase, PascalCase with an inner capital, snake_case / SCREAMING_SNAKE, {@code _private},
 *       {@code __dunder__} and {@code $store};</li>
 *   <li>dotted or hash names ({@code Foo.bar}, {@code Foo#bar}, {@code com.acme.Foo}); an all-lowercase one
 *       with two parts ({@code res.send}) is also tried whole, and one such as {@code cart.get_total} also gives
 *       its last name when that is code-shaped;</li>
 *   <li>calls ({@code bar()});</li>
 *   <li>a capitalised word next to class/interface/enum/record/struct ("the Main class"),
 *       and a word after method/function/func/def ("method save", "def load").</li>
 * </ul>
 *
 * <p>{@code symbols} are matched against chunk symbol names ({@code Type} or
 * {@code Type.member}); {@code pathFragments} are lower-cased package paths such as
 * {@code /com/acme/billing/} matched against file paths.
 *
 * @param symbols       symbol candidates, most specific first
 * @param pathFragments package path fragments
 */
public record QuestionIdentifiers(List<String> symbols, List<String> pathFragments) {

    static final int MAX_SYMBOLS = 8;
    static final int MAX_PATHS = 4;

    private static final Pattern BACKTICK_SPAN = Pattern.compile("(`+)([^`\\r\\n]+?)\\1");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z_$][\\w$]*(?:[.#][A-Za-z_$][\\w$]*)*(?:\\(\\))?");
    private static final Pattern TYPE_PHRASE = Pattern.compile(
            "\\b(?:class|interface|enum|record|struct)\\s+([A-Z][\\w$]*)"
                    + "|\\b([A-Z][\\w$]*)\\s+(?:class|interface|enum|record|struct)\\b");
    private static final Pattern MEMBER_PHRASE = Pattern.compile(
            "\\b(?:method|function|func|def)\\s+([A-Za-z_$][\\w$]*)|\\b([a-z_$][\\w$]*)\\s+(?:method|function)\\b");

    private static final Set<String> NOISE = Set.of(
            "public", "private", "protected", "static", "final", "void", "return", "new", "null", "true",
            "false", "this", "class", "interface", "enum", "record", "import", "package", "extends",
            "implements", "the", "and", "or", "of", "in", "is", "a", "an", "to", "how", "what", "kya",
            "hai", "kaise", "does", "do", "which", "where", "why");

    private static final Set<String> FILE_EXTENSIONS = Set.of(
            "py", "js", "jsx", "mjs", "cjs", "ts", "tsx", "go", "java", "kt", "json", "yml", "yaml", "toml", "xml",
            "md", "txt", "cfg", "ini", "sql", "html", "css", "sh", "lock", "properties", "gradle", "mod");

    public QuestionIdentifiers {
        symbols = List.copyOf(symbols);
        pathFragments = List.copyOf(pathFragments);
    }

    public boolean isEmpty() {
        return symbols.isEmpty() && pathFragments.isEmpty();
    }

    public static QuestionIdentifiers parse(String question) {

        if (question == null || question.isBlank()) {
            return new QuestionIdentifiers(List.of(), List.of());
        }

        Set<String> symbols = new LinkedHashSet<>();
        Set<String> paths = new LinkedHashSet<>();

        // 1. Backticked code: every identifier token counts.
        Matcher span = BACKTICK_SPAN.matcher(question);
        StringBuilder prose = new StringBuilder();
        int last = 0;
        while (span.find()) {
            prose.append(question, last, span.start()).append(' ');
            last = span.end();
            Matcher t = TOKEN.matcher(span.group(2));
            while (t.find()) {
                add(t.group(), true, symbols, paths);
            }
        }
        prose.append(question.substring(last));
        String text = prose.toString();

        // 2. Phrases: "the Main class", "class Main", "method save", "save method".
        collectGroups(TYPE_PHRASE.matcher(text), symbols, paths);
        collectGroups(MEMBER_PHRASE.matcher(text), symbols, paths);

        // 3. Code-shaped tokens in prose.
        Matcher t = TOKEN.matcher(text);
        while (t.find()) {
            String token = t.group();
            if (isCodeShaped(token)) {
                add(token, false, symbols, paths);
            }
        }

        return new QuestionIdentifiers(
                symbols.stream().limit(MAX_SYMBOLS).toList(),
                paths.stream().limit(MAX_PATHS).toList());
    }

    /** True for camelCase, inner-capital PascalCase, snake_case, _private, $store, dotted/hash names and calls. */
    static boolean isCodeShaped(String token) {
        String t = token.endsWith("()") ? token.substring(0, token.length() - 2) : token;
        if (token.endsWith("()") && !t.isEmpty()) {
            return true;
        }
        if (t.matches("[A-Za-z_$][\\w$]*(?:[.#][A-Za-z_$][\\w$]*)+")) {
            for (String seg : t.split("[.#]")) {
                if (seg.length() < 2) {
                    return false;   // "e.g", "i.e"
                }
            }
            return true;
        }
        return t.matches("[a-z][a-z0-9]*[A-Z][\\w$]*")
                || t.matches("[A-Z][a-z0-9]+[A-Z][\\w$]*")
                || t.matches("[A-Za-z][A-Za-z0-9]*_[\\w$]+")
                || t.matches("_+[A-Za-z0-9][\\w$]*")
                || t.matches("\\$[A-Za-z_][\\w$]*");
    }

    private static void collectGroups(Matcher m, Set<String> symbols, Set<String> paths) {
        while (m.find()) {
            for (int g = 1; g <= m.groupCount(); g++) {
                if (m.group(g) != null) {
                    add(m.group(g), true, symbols, paths);
                }
            }
        }
    }

    private static void add(String raw, boolean explicit, Set<String> symbols, Set<String> paths) {

        String token = raw.endsWith("()") ? raw.substring(0, raw.length() - 2) : raw;
        token = token.replace('#', '.');

        if (token.length() < 2 || NOISE.contains(token.toLowerCase(Locale.ROOT))) {
            return;
        }

        String[] segments = token.split("\\.");
        if (segments.length == 1) {
            if (explicit || isCodeShaped(raw) || raw.endsWith("()")) {
                symbols.add(token);
            }
            return;
        }

        // Leading lower-case segments are a package; the rest (from the first
        // capitalised segment) is a symbol such as Type or Type.member.
        int firstType = -1;
        for (int i = 0; i < segments.length; i++) {
            if (!segments[i].isEmpty() && Character.isUpperCase(segments[i].charAt(0))) {
                firstType = i;
                break;
            }
        }

        if (firstType < 0) {
            paths.add(pathFragment(segments, segments.length));
            // res.send or app.listen is how JavaScript names a member function; three or more parts
            // (com.acme.billing, os.path.join) read as a package, and name.ext as a file
            if (segments.length == 2 && !FILE_EXTENSIONS.contains(segments[1])) {
                symbols.add(token);
            }
            // module.function in Python and Go, or receiver.method: the last name is still worth looking up
            String last = segments[segments.length - 1];
            if (isCodeShaped(last)) {
                symbols.add(last);
            }
            return;
        }
        // A one-segment prefix ("/in/", "/com/") would match nearly every path.
        if (firstType >= 2) {
            paths.add(pathFragment(segments, firstType));
        }
        // Mixed-case package names (com.Acme.Billing.Service) are common enough
        // that a long dotted name is also tried as a whole package path.
        if (segments.length >= 3) {
            paths.add(pathFragment(segments, segments.length));
        }
        symbols.add(String.join(".", List.of(segments).subList(firstType, segments.length)));
    }

    private static String pathFragment(String[] segments, int count) {
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            parts.add(segments[i].toLowerCase(Locale.ROOT));
        }
        return "/" + String.join("/", parts) + "/";
    }
}
