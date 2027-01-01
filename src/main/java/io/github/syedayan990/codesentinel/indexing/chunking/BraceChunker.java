package io.github.syedayan990.codesentinel.indexing.chunking;

import io.github.syedayan990.codesentinel.indexing.Language;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JavaScript, TypeScript and Go by braces: functions, classes and their methods, and each language's type
 * declarations, with the comments and decorators directly above. Strings, template literals, comments, Go raw strings
 * and runes are blanked out before brackets are matched, so braces inside them never count. Only the top level and
 * class, namespace and module bodies are searched; a function's body stays one unit. When anything does not close,
 * the whole file falls back to {@link LineChunker}.
 */
public class BraceChunker {

    private static final String ID = "[A-Za-z_$][\\w$]*";

    private static final Pattern JS_FUNCTION = Pattern.compile(
            "(?:export\\s+(?:default\\s+)?)?(?:declare\\s+)?(?:async\\s+)?function\\b\\s*\\*?\\s*(" + ID + ")?");
    private static final Pattern JS_CLASS = Pattern.compile(
            "(?:export\\s+(?:default\\s+)?)?(?:declare\\s+)?(?:abstract\\s+)?class\\b\\s*(" + ID + ")?");
    private static final Pattern JS_VARIABLE = Pattern.compile(
            "(?:export\\s+)?(?:const|let|var)\\s+(" + ID + ")\\s*(?::[^=]+)?=\\s*");
    private static final Pattern JS_EXPORTS = Pattern.compile("(?:module\\.)?exports\\.(" + ID + ")\\s*=\\s*");
    /** {@code res.send = ...} and {@code Foo.prototype.bar = ...}: how Express-style code defines its API. */
    private static final Pattern JS_MEMBER = Pattern.compile(
            "(" + ID + ")(?:\\.prototype)?\\.(" + ID + ")\\s*=(?![=>])\\s*");
    /** Objects whose members are exports or instance state rather than an API of their own. */
    private static final Set<String> NOT_OWNERS = Set.of("module", "exports", "this");
    private static final Pattern TS_INTERFACE = Pattern.compile(
            "(?:export\\s+)?(?:declare\\s+)?interface\\s+(" + ID + ")");
    private static final Pattern TS_ENUM = Pattern.compile(
            "(?:export\\s+)?(?:declare\\s+)?(?:const\\s+)?enum\\s+(" + ID + ")");
    private static final Pattern TS_OBJECT_TYPE = Pattern.compile(
            "(?:export\\s+)?(?:declare\\s+)?type\\s+(" + ID + ")[^=]*=\\s*\\{");
    private static final Pattern TS_NAMESPACE = Pattern.compile(
            "(?:export\\s+)?(?:declare\\s+)?(?:namespace|module)\\s+(" + ID + "(?:\\." + ID + ")*|'[^']*'|\"[^\"]*\")");
    private static final Pattern MEMBER_METHOD = Pattern.compile(
            "(?:(?:public|private|protected|static|readonly|abstract|async|override|declare|get|set)\\s+)*\\*?\\s*"
                    + "(#?" + ID + ")\\s*(?:<[^>()]*>)?\\s*\\(");
    private static final Pattern MEMBER_FIELD = Pattern.compile(
            "(?:(?:public|private|protected|static|readonly|override)\\s+)*(#?" + ID + ")\\s*(?::[^=]+)?=\\s*");
    private static final Pattern GO_FUNC = Pattern.compile(
            "func\\s+(?:\\(\\s*(?:[A-Za-z_]\\w*\\s+)?\\*?\\s*([A-Za-z_]\\w*)(?:\\[[^\\]]*\\])?\\s*\\)\\s*)?"
                    + "([A-Za-z_]\\w*)\\s*(?:\\[[^\\]]*\\])?\\s*\\(");
    private static final Pattern GO_TYPE = Pattern.compile(
            "type\\s+([A-Za-z_]\\w*)(?:\\[[^\\]]*\\])?\\s+(struct|interface)\\s*\\{");

    private static final Set<String> NOT_METHOD_NAMES = Set.of("if", "for", "while", "switch", "catch", "return",
            "function", "new", "else", "do", "try", "with");

    /** Signature scans never look further than this; a real header is far shorter. */
    private static final int MAX_HEADER_CHARS = 2_000;

    private final LineChunker fallback;

    public BraceChunker(LineChunker fallback) {
        this.fallback = fallback;
    }

    public ChunkResult chunk(String filePath, String source, Language language) {
        String name = language.name().toLowerCase(Locale.ROOT);
        try {
            Text text = Text.of(source, language == Language.GO);
            if (text != null) {
                List<Declaration> found = new ArrayList<>();
                new Scanner(text, language, found).block(1, text.lines.length - 1, 0, null, false);
                if (!found.isEmpty()) {
                    return DeclarationChunks.build(filePath, name, source.split("\\R", -1), found);
                }
            }
        } catch (RuntimeException e) {
            // an odd file is indexed in line windows, as before
        }
        return fallback.chunk(filePath, source, name);
    }

    /** What the scanner reads: the blanked source, where each bracket closes, and depths at each line start. */
    static final class Text {
        final String source;
        final String code;
        final String[] lines;
        final int[] lineStart;
        final int[] partner;
        final int[] braceDepth;
        final int[] parenDepth;

        private Text(String source, String code, String[] lines, int[] lineStart, int[] partner, int[] braceDepth,
                     int[] parenDepth) {
            this.source = source;
            this.code = code;
            this.lines = lines;
            this.lineStart = lineStart;
            this.partner = partner;
            this.braceDepth = braceDepth;
            this.parenDepth = parenDepth;
        }

        static Text of(String source, boolean go) {
            char[] out = source.toCharArray();
            if (!new Blanker(source, out, go).code(false)) {
                return null;
            }
            String[] split = source.split("\\R", -1);
            String[] lines = new String[split.length + 1];
            System.arraycopy(split, 0, lines, 1, split.length);
            int[] starts = DeclarationChunks.lineStarts(source, split.length);
            int[] partner = new int[out.length];
            int[] braceDepth = new int[split.length + 2];
            int[] parenDepth = new int[split.length + 2];
            if (!match(out, starts, split.length, partner, braceDepth, parenDepth)) {
                return null;
            }
            return new Text(source, new String(out), lines, starts, partner, braceDepth, parenDepth);
        }

        /** Pairs every bracket with its partner; false when any is unmatched or mismatched. */
        private static boolean match(char[] code, int[] starts, int lineCount, int[] partner, int[] braceDepth,
                                     int[] parenDepth) {
            Deque<Integer> braces = new ArrayDeque<>();
            Deque<Integer> parens = new ArrayDeque<>();
            int line = 1;
            for (int i = 0; i <= code.length; i++) {
                while (line <= lineCount && starts[line] == i) {
                    braceDepth[line] = braces.size();
                    parenDepth[line++] = parens.size();
                }
                if (i == code.length) {
                    break;
                }
                char c = code[i];
                if (c == '{') {
                    braces.push(i);
                } else if (c == '(' || c == '[') {
                    parens.push(i);
                } else if (c == '}' || c == ')' || c == ']') {
                    Deque<Integer> open = c == '}' ? braces : parens;
                    char expected = c == '}' ? '{' : c == ')' ? '(' : '[';
                    if (open.isEmpty() || code[open.peek()] != expected) {
                        return false;
                    }
                    int o = open.pop();
                    partner[o] = i;
                    partner[i] = o;
                }
            }
            return braces.isEmpty() && parens.isEmpty();
        }

        int lineOf(int offset) {
            int lo = 1;
            int hi = lines.length - 1;
            while (lo < hi) {
                int mid = (lo + hi + 1) >>> 1;
                if (lineStart[mid] <= offset) {
                    lo = mid;
                } else {
                    hi = mid - 1;
                }
            }
            return lo;
        }

        int lineEnd(int line) {
            return lineStart[line] + lines[line].length();
        }

        /** Offset of the first non-blank code character of a line, or -1. */
        int firstCode(int line) {
            for (int i = lineStart[line]; i < lineEnd(line); i++) {
                if (!Character.isWhitespace(code.charAt(i))) {
                    return i;
                }
            }
            return -1;
        }

        int skipSpaces(int i) {
            while (i < code.length() && Character.isWhitespace(code.charAt(i))) {
                i++;
            }
            return i;
        }
    }

    /** Blanks comments and the contents of strings and literals, keeping every line break. */
    private static final class Blanker {
        private static final String REGEX_AFTER = "(,=:[!&|?{};+-*%~^";
        private static final Set<String> REGEX_AFTER_WORDS = Set.of("return", "typeof", "case", "do", "else",
                "in", "of", "new", "delete", "void", "throw", "instanceof", "yield", "await");

        private final String s;
        private final char[] out;
        private final boolean go;
        private int i;

        Blanker(String s, char[] out, boolean go) {
            this.s = s;
            this.out = out;
            this.go = go;
        }

        /** Code up to the end of the file, or inside a template's ${...} up to and including its closing brace. */
        boolean code(boolean templateExpression) {
            int depth = 0;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (templateExpression && c == '}' && depth == 0) {
                    i++;
                    return true;
                }
                if (c == '/' && next() == '/') {
                    lineComment();
                } else if (c == '/' && next() == '*') {
                    if (!blockComment()) {
                        return false;
                    }
                } else if (c == '\'' || c == '"') {
                    quoted(c);
                } else if (c == '`') {
                    if (!(go ? rawString() : template())) {
                        return false;
                    }
                } else if (c == '/' && !go && regexMayStart()) {
                    regex();
                } else {
                    depth += c == '{' ? 1 : c == '}' ? -1 : 0;
                    i++;
                }
            }
            return !templateExpression;
        }

        private char next() {
            return i + 1 < s.length() ? s.charAt(i + 1) : 0;
        }

        private void lineComment() {
            int start = i;
            while (i < s.length() && !DeclarationChunks.isLineBreak(s.charAt(i))) {
                i++;
            }
            blank(start, i);
        }

        private boolean blockComment() {
            int end = s.indexOf("*/", i + 2);
            if (end < 0) {
                return false;
            }
            blank(i, end + 2);
            i = end + 2;
            return true;
        }

        /**
         * A quote ends on its own line. An unclosed one is read as a plain character, which keeps JSX text such as
         * "Don't" from swallowing the rest of the file.
         */
        private void quoted(char q) {
            for (int j = i + 1; j < s.length(); j++) {
                char c = s.charAt(j);
                if (c == '\\') {
                    j++;
                } else if (c == q) {
                    blank(i + 1, j);
                    i = j + 1;
                    return;
                } else if (DeclarationChunks.isLineBreak(c)) {
                    break;
                }
            }
            i++;
        }

        private boolean rawString() {
            int end = s.indexOf('`', i + 1);
            if (end < 0) {
                return false;
            }
            blank(i + 1, end);
            i = end + 1;
            return true;
        }

        /** A whole template literal is blanked, nested ${...} expressions and their own templates included. */
        private boolean template() {
            int start = i++;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == '\\') {
                    i += 2;
                } else if (c == '`') {
                    blank(start, ++i);
                    return true;
                } else if (c == '$' && next() == '{') {
                    i += 2;
                    if (!code(true)) {
                        return false;
                    }
                } else {
                    i++;
                }
            }
            return false;
        }

        /**
         * Regex literals are recognised approximately: a slash starts one only after an operator, an opening
         * bracket, a comma or semicolon, the start of the file or a keyword such as return, and the literal must
         * close on the same line. Anything else is division.
         */
        private boolean regexMayStart() {
            int j = i - 1;
            while (j >= 0 && Character.isWhitespace(out[j])) {
                j--;
            }
            if (j < 0 || REGEX_AFTER.indexOf(out[j]) >= 0) {
                return true;
            }
            int end = j + 1;
            while (j >= 0 && Character.isLetter(out[j])) {
                j--;
            }
            return REGEX_AFTER_WORDS.contains(new String(out, j + 1, end - j - 1));
        }

        private void regex() {
            boolean inClass = false;
            for (int j = i + 1; j < s.length() && !DeclarationChunks.isLineBreak(s.charAt(j)); j++) {
                char c = s.charAt(j);
                if (c == '\\') {
                    j++;
                } else if (c == '[') {
                    inClass = true;
                } else if (c == ']') {
                    inClass = false;
                } else if (c == '/' && !inClass) {
                    blank(i + 1, j);
                    i = j + 1;
                    return;
                }
            }
            i++;
        }

        private void blank(int from, int to) {
            for (int k = from; k < Math.min(to, out.length); k++) {
                if (!DeclarationChunks.isLineBreak(out[k])) {
                    out[k] = ' ';
                }
            }
        }
    }

    /** Finds declarations among the statements of the top level and of class, namespace and module bodies. */
    private static final class Scanner {
        private final Text t;
        private final Language language;
        private final List<Declaration> out;

        Scanner(Text t, Language language, List<Declaration> out) {
            this.t = t;
            this.language = language;
            this.out = out;
        }

        /** The unit found at a statement, and the opening brace of a body to search in turn, or -1. */
        private record Found(Declaration declaration, int searchBody) {
        }

        void block(int first, int last, int depth, String parent, boolean classBody) {
            int floor = first;
            for (int k = first; k <= last; k++) {
                int at = t.braceDepth[k] == depth && t.parenDepth[k] == 0 ? t.firstCode(k) : -1;
                if (at < 0) {
                    continue;
                }
                Found f = classBody ? member(k, at, floor, parent) : statement(k, at, floor, parent);
                if (f == null) {
                    if (t.code.charAt(at) != '@') {
                        floor = k + 1;
                    }
                    continue;
                }
                out.add(f.declaration());
                if (f.searchBody() >= 0) {
                    int close = t.partner[f.searchBody()];
                    block(t.lineOf(f.searchBody()) + 1, t.lineOf(close), depth + 1, f.declaration().qualifiedName(),
                            "CLASS".equals(f.declaration().kind()));
                }
                k = f.declaration().endLine();
                floor = k + 1;
            }
        }

        private Found statement(int k, int at, int floor, String parent) {
            return language == Language.GO ? goStatement(k, at, floor) : jsStatement(k, at, floor, parent);
        }

        private Found jsStatement(int k, int at, int floor, String parent) {
            Matcher m;
            if ((m = match(JS_FUNCTION, k, at)) != null) {
                return function(k, at, floor, parent, nameOr(m, "default"), m.end());
            }
            if ((m = match(JS_CLASS, k, at)) != null) {
                return type(k, at, floor, parent, nameOr(m, "default"), "CLASS", bodyBrace(m.end(), false), true);
            }
            if ((m = match(JS_VARIABLE, k, at)) != null || (m = match(JS_EXPORTS, k, at)) != null) {
                return functionValue(k, at, floor, parent, m.group(1), m.end());
            }
            if ((m = match(JS_MEMBER, k, at)) != null && !NOT_OWNERS.contains(m.group(1))) {
                return memberAssignment(k, at, floor, m);
            }
            if (language != Language.TYPESCRIPT) {
                return null;
            }
            if ((m = match(TS_INTERFACE, k, at)) != null) {
                return type(k, at, floor, parent, m.group(1), "INTERFACE", bodyBrace(m.end(), false), false);
            }
            if ((m = match(TS_ENUM, k, at)) != null) {
                return type(k, at, floor, parent, m.group(1), "ENUM", bodyBrace(m.end(), false), false);
            }
            if ((m = match(TS_OBJECT_TYPE, k, at)) != null) {
                return type(k, at, floor, parent, m.group(1), "TYPE", m.end() - 1, false);
            }
            if ((m = match(TS_NAMESPACE, k, at)) != null) {
                String name = t.source.substring(m.start(1), m.end(1)).replaceAll("^['\"]|['\"]$", "");
                return type(k, at, floor, parent, name, "NAMESPACE", bodyBrace(m.end(), false), true);
            }
            return null;
        }

        /**
         * A function assigned to an object's member, named after the object: {@code res.send}, or {@code Foo.bar}
         * for a prototype method. In a chained assignment the first target names the chunk and every further target
         * becomes an alias, so one set of lines is indexed once but found under each name.
         */
        private Found memberAssignment(int k, int at, int floor, Matcher first) {
            List<String> aliases = new ArrayList<>();
            int from = first.end();
            Matcher next = JS_MEMBER.matcher(t.code).region(from, t.lineEnd(k));
            while (next.lookingAt() && !NOT_OWNERS.contains(next.group(1))) {
                aliases.add(next.group(1) + "." + next.group(2));
                from = next.end();
                next.region(from, t.lineEnd(k));
            }
            Found found = functionValue(k, at, floor, first.group(1), first.group(2), from);
            return found == null || aliases.isEmpty() ? found
                    : new Found(found.declaration().withAliases(aliases), found.searchBody());
        }

        private Found member(int k, int at, int floor, String parent) {
            Matcher m = match(MEMBER_METHOD, k, at);
            if (m != null && !NOT_METHOD_NAMES.contains(m.group(1))) {
                return function(k, at, floor, parent, m.group(1), m.end() - 1);
            }
            m = match(MEMBER_FIELD, k, at);
            return m == null ? null : functionValue(k, at, floor, parent, m.group(1), m.end());
        }

        private Found goStatement(int k, int at, int floor) {
            Matcher m;
            if ((m = match(GO_FUNC, k, at)) != null) {
                return function(k, at, floor, m.group(1), m.group(2), m.end() - 1);
            }
            if ((m = match(GO_TYPE, k, at)) != null) {
                String kind = "struct".equals(m.group(2)) ? "STRUCT" : "INTERFACE";
                return type(k, at, floor, null, m.group(1), kind, m.end() - 1, false);
            }
            return null;
        }

        /** A function whose parameters start at or after {@code from} and whose body is a brace block. */
        private Found function(int k, int at, int floor, String parent, String name, int from) {
            int open = bodyBrace(from, language == Language.GO);
            if (open < 0) {
                return null;
            }
            int close = t.partner[open];
            int after = t.skipSpaces(close + 1);
            if (after < t.code.length() && t.code.charAt(after) == '{') {
                open = after;              // the first block was an object return type, the body comes next
                close = t.partner[open];
            }
            return new Found(declaration(k, at, floor, parent, name, "METHOD", open, close), -1);
        }

        /**
         * A variable or field holding a function: {@code function (...) {...}}, or an arrow whose body is a block
         * or a parenthesised expression (a component returning JSX over several lines).
         */
        private Found functionValue(int k, int at, int floor, String parent, String name, int from) {
            int i = t.skipSpaces(from);
            if (t.code.startsWith("async", i) && !Character.isLetterOrDigit(charAt(i + 5))) {
                i = t.skipSpaces(i + 5);
            }
            if (t.code.startsWith("function", i) && !Character.isLetterOrDigit(charAt(i + 8))) {
                return function(k, at, floor, parent, name, i + 8);
            }
            int body = arrowBody(i);
            if (body < 0) {
                return null;
            }
            return new Found(declaration(k, at, floor, parent, name, "METHOD", body, t.partner[body]), -1);
        }

        /** The opening bracket of an arrow function's body: {@code params => {} } or {@code params => (...)}. */
        private int arrowBody(int i) {
            if (charAt(i) == '(') {
                i = t.partner[i] + 1;
            } else if (Character.isJavaIdentifierStart(charAt(i))) {
                while (Character.isJavaIdentifierPart(charAt(i))) {
                    i++;
                }
            } else {
                return -1;
            }
            i = t.skipSpaces(i);
            if (charAt(i) == ':') {
                i = returnTypeEnd(i + 1);
            }
            if (i < 0 || !t.code.startsWith("=>", i)) {
                return -1;
            }
            int body = t.skipSpaces(i + 2);
            if (charAt(body) == '{') {
                return body;
            }
            // x => (x * 2) on one line is an expression, not a unit worth its own chunk
            boolean spansLines = charAt(body) == '(' && t.lineOf(t.partner[body]) > t.lineOf(body);
            return spansLines ? body : -1;
        }

        /** Skips an arrow's return type up to its "=>", staying on the line; -1 when there is none. */
        private int returnTypeEnd(int i) {
            for (int j = i; j < t.code.length() && j < i + MAX_HEADER_CHARS; j++) {
                char c = t.code.charAt(j);
                if (c == '(' || c == '[' || c == '{') {
                    j = t.partner[j];
                } else if (c == '=' && charAt(j + 1) == '>') {
                    return j;
                } else if (c == ';' || c == '=' || DeclarationChunks.isLineBreak(c)) {
                    return -1;
                }
            }
            return -1;
        }

        /**
         * The body's opening brace: the first "{" outside parentheses, brackets and, in JS and TS, type arguments, so
         * the braces of {@code Repo<T extends { id: string }>} or {@code Promise<{ name: string }>} are skipped. A ";"
         * or an unopened "}" first means there is no body (a signature or an abstract member); a Go header also ends
         * at its line break. A ">" that closes more than was opened means the header is not understood, and the
         * declaration is left to the line chunks rather than given a guessed end.
         */
        private int bodyBrace(int from, boolean go) {
            int angles = 0;
            for (int j = from; j < t.code.length() && j < from + MAX_HEADER_CHARS; j++) {
                char c = t.code.charAt(j);
                if (c == '(' || c == '[') {
                    j = t.partner[j];
                } else if (!go && c == '<') {
                    angles++;
                } else if (!go && c == '>' && charAt(j - 1) != '=' && --angles < 0) {
                    return -1;
                } else if (c == '{' && angles == 0) {
                    return j;
                } else if (c == '{') {
                    j = t.partner[j];
                } else if (c == ';' || c == '}' || (go && DeclarationChunks.isLineBreak(c))) {
                    return -1;
                }
            }
            return -1;
        }

        private Found type(int k, int at, int floor, String parent, String name, String kind, int open,
                           boolean searchBody) {
            if (open < 0) {
                return null;
            }
            Declaration d = declaration(k, at, floor, parent, name, kind, open, t.partner[open]);
            return new Found(d, searchBody ? open : -1);
        }

        private Declaration declaration(int k, int at, int floor, String parent, String name, String kind,
                                        int open, int close) {
            int start = attachStart(k, floor);
            String signature = DeclarationChunks.signature(t.source.substring(at, open));
            return new Declaration(name, kind, parent, k, start, t.lineOf(open), t.lineOf(close), signature,
                    decorators(start, k));
        }

        /** Comment and decorator lines directly above line k, never above {@code floor}. */
        private int attachStart(int k, int floor) {
            int start = k;
            for (int j = k - 1; j >= floor; j--) {
                if (t.lines[j].isBlank()) {
                    break;
                }
                if (t.parenDepth[j] > 0) {
                    continue;              // inside a multi-line decorator, kept only if its @ line is reached
                }
                int code = t.firstCode(j);
                if (code >= 0 && t.code.charAt(code) != '@') {
                    break;
                }
                start = j;
            }
            return start;
        }

        private List<String> decorators(int start, int k) {
            List<String> found = new ArrayList<>();
            for (int j = start; j < k; j++) {
                int code = t.firstCode(j);
                if (t.parenDepth[j] == 0 && code >= 0 && t.code.charAt(code) == '@') {
                    found.add(t.lines[j].strip());
                }
            }
            return found;
        }

        private Matcher match(Pattern p, int line, int at) {
            Matcher m = p.matcher(t.code).region(at, t.lineEnd(line));
            return m.lookingAt() ? m : null;
        }

        private String nameOr(Matcher m, String anonymous) {
            return m.group(1) == null ? anonymous : m.group(1);
        }

        private char charAt(int i) {
            return i >= 0 && i < t.code.length() ? t.code.charAt(i) : 0;
        }
    }
}
