package io.github.syedayan990.codesentinel.indexing.chunking;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Python by indentation: top-level classes and functions, and the methods and nested classes of a class body, each
 * with the decorators and comments directly above it. A function's body, nested functions included, stays one unit.
 * Strings and comments are blanked out first, so a {@code def} inside a docstring is text. When a string or bracket
 * never closes, the whole file falls back to {@link LineChunker}.
 */
public class PythonChunker {

    private static final Pattern DEF = Pattern.compile("(?:async\\s+)?def\\s+([A-Za-z_]\\w*)\\s*\\(");
    private static final Pattern CLASS = Pattern.compile("class\\s+([A-Za-z_]\\w*)");

    private final LineChunker fallback;

    public PythonChunker(LineChunker fallback) {
        this.fallback = fallback;
    }

    public ChunkResult chunk(String filePath, String source) {
        try {
            Scan scan = Scan.of(source);
            if (scan != null) {
                List<Declaration> found = new ArrayList<>();
                scan.block(1, scan.lines.length - 1, null, found);
                if (!found.isEmpty()) {
                    String[] lines = source.split("\\R", -1);
                    return DeclarationChunks.build(filePath, "python", lines, found);
                }
            }
        } catch (RuntimeException e) {
            // an odd file is indexed in line windows, as before
        }
        return fallback.chunk(filePath, source, "python");
    }

    /** Per-line view of a file whose strings and comments are blanked; arrays are 1-based. */
    private static final class Scan {
        final String[] lines;
        final String[] code;
        final int[] depth;
        final boolean[] inString;

        private Scan(String[] lines, String[] code, int[] depth, boolean[] inString) {
            this.lines = lines;
            this.code = code;
            this.depth = depth;
            this.inString = inString;
        }

        static Scan of(String source) {
            char[] out = source.toCharArray();
            boolean[] inside = new boolean[out.length + 1];
            if (!blank(source, out, inside)) {
                return null;
            }
            String[] split = source.split("\\R", -1);
            String[] codeSplit = new String(out).split("\\R", -1);
            int[] starts = DeclarationChunks.lineStarts(source, split.length);
            String[] lines = new String[split.length + 1];
            String[] code = new String[split.length + 1];
            int[] depth = new int[split.length + 2];
            boolean[] inString = new boolean[split.length + 1];
            int running = 0;
            for (int k = 1; k <= split.length; k++) {
                lines[k] = split[k - 1];
                code[k] = codeSplit[k - 1];
                depth[k] = running;
                inString[k] = starts[k] < out.length && inside[starts[k]];
                running += bracketBalance(code[k]);
                if (running < 0) {
                    return null;
                }
            }
            return running == 0 ? new Scan(lines, code, depth, inString) : null;
        }

        /** Blanks comments and the contents of strings in {@code out}; false when a string never closes. */
        private static boolean blank(String s, char[] out, boolean[] inside) {
            int i = 0;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == '#') {
                    while (i < s.length() && !DeclarationChunks.isLineBreak(s.charAt(i))) {
                        out[i] = ' ';
                        inside[i++] = true;
                    }
                } else if (c == '\'' || c == '"') {
                    boolean triple = s.startsWith(String.valueOf(c).repeat(3), i);
                    int quote = triple ? 3 : 1;
                    int end = triple ? closeTriple(s, i + 3, c) : closeSingle(s, i + 1, c);
                    if (end < 0) {
                        return false;
                    }
                    for (int k = i; k < end; k++) {
                        inside[k] = true;
                        if (k >= i + quote && k < end - quote && !DeclarationChunks.isLineBreak(s.charAt(k))) {
                            out[k] = ' ';
                        }
                    }
                    i = end;
                } else {
                    i++;
                }
            }
            return true;
        }

        private static int closeTriple(String s, int from, char q) {
            for (int j = from; j < s.length(); j++) {
                if (s.charAt(j) == '\\') {
                    j++;
                } else if (s.charAt(j) == q && s.startsWith(String.valueOf(q).repeat(3), j)) {
                    return j + 3;
                }
            }
            return -1;
        }

        private static int closeSingle(String s, int from, char q) {
            for (int j = from; j < s.length(); j++) {
                char c = s.charAt(j);
                if (c == '\\') {
                    j++;
                } else if (c == q) {
                    return j + 1;
                } else if (DeclarationChunks.isLineBreak(c)) {
                    return -1;
                }
            }
            return -1;
        }

        private static int bracketBalance(String code) {
            int balance = 0;
            for (int i = 0; i < code.length(); i++) {
                char c = code.charAt(i);
                if (c == '(' || c == '[' || c == '{') {
                    balance++;
                } else if (c == ')' || c == ']' || c == '}') {
                    balance--;
                }
            }
            return balance;
        }

        /** Declarations among the statements of lines first..last whose indentation is the block's. */
        void block(int first, int last, String parent, List<Declaration> out) {
            int indent = -1;
            int floor = first;
            for (int k = first; k <= last; k++) {
                if (!statementStart(k)) {
                    continue;
                }
                if (indent < 0) {
                    indent = indent(k);
                }
                String stmt = code[k].strip();
                Matcher def = DEF.matcher(stmt);
                Matcher cls = CLASS.matcher(stmt);
                boolean isDef = def.lookingAt();
                if (indent(k) != indent || (!isDef && !cls.lookingAt())) {
                    if (indent(k) == indent && !stmt.startsWith("@")) {
                        floor = k + 1;
                    }
                    continue;
                }
                Declaration d = declaration(k, floor, last, indent, isDef ? def.group(1) : cls.group(1), isDef,
                        parent);
                out.add(d);
                if (!isDef && d.endLine() > d.headerEndLine()) {
                    block(d.headerEndLine() + 1, d.endLine(), d.qualifiedName(), out);
                }
                k = d.endLine();
                floor = k + 1;
            }
        }

        private Declaration declaration(int k, int floor, int last, int indent, String name, boolean isDef,
                                        String parent) {
            int headerEnd = k;
            while (headerEnd < last && depth[headerEnd + 1] > 0) {
                headerEnd++;
            }
            boolean hasBlock = code[headerEnd].stripTrailing().endsWith(":");
            int end = hasBlock ? bodyEnd(headerEnd, indent, last) : headerEnd;
            int start = attachStart(k, floor);
            String header = String.join(" ", java.util.Arrays.copyOfRange(lines, k, headerEnd + 1)).strip();
            if (hasBlock && header.endsWith(":")) {
                header = header.substring(0, header.length() - 1);
            }
            return new Declaration(name, isDef ? "METHOD" : "CLASS", parent, k, start, headerEnd, end,
                    DeclarationChunks.signature(header), decorators(start, k));
        }

        /** The last line of a body: deeper lines, and lines inside a string or brackets, whatever their indent. */
        private int bodyEnd(int headerEnd, int indent, int last) {
            int end = headerEnd;
            for (int j = headerEnd + 1; j <= last; j++) {
                if (lines[j].isBlank()) {
                    continue;
                }
                if (depth[j] > 0 || inString[j] || indent(j) > indent) {
                    end = j;
                } else if (!code[j].isBlank()) {
                    break;
                }
            }
            return end;
        }

        /** Decorator and comment lines directly above line k, never above {@code floor}. */
        private int attachStart(int k, int floor) {
            int start = k;
            for (int j = k - 1; j >= floor; j--) {
                if (lines[j].isBlank()) {
                    break;
                }
                if (depth[j] > 0 || inString[j]) {
                    continue;              // inside a multi-line decorator, kept only if its @ line is reached
                }
                String t = lines[j].strip();
                if (!t.startsWith("@") && !t.startsWith("#")) {
                    break;
                }
                start = j;
            }
            return start;
        }

        private List<String> decorators(int start, int k) {
            List<String> found = new ArrayList<>();
            for (int j = start; j < k; j++) {
                if (depth[j] == 0 && !inString[j] && code[j].strip().startsWith("@")) {
                    found.add(lines[j].strip());
                }
            }
            return found;
        }

        private boolean statementStart(int k) {
            return depth[k] == 0 && !inString[k] && !code[k].isBlank();
        }

        /** Leading whitespace width, a tab moving to the next multiple of 8 as Python counts it. */
        private int indent(int k) {
            int width = 0;
            for (int i = 0; i < lines[k].length(); i++) {
                char c = lines[k].charAt(i);
                if (c == ' ') {
                    width++;
                } else if (c == '\t') {
                    width = (width / 8 + 1) * 8;
                } else {
                    break;
                }
            }
            return width;
        }
    }
}
