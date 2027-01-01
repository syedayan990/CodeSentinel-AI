package io.github.syedayan990.codesentinel.indexing.chunking;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Turns the declarations a structure scanner found into chunks, with the conventions of {@link JavaAstChunker}:
 * a METHOD chunk per function in line windows, named {@code Type.method}; a TYPE chunk whose lines are the header
 * and whose content is an overview of the type. Unlike Java, every line outside a function is kept too, as LINES
 * windows named after the innermost type around it, so the verbatim chunks of a file always add up to the file.
 */
final class DeclarationChunks {

    /** A gap holding only closing brackets adds nothing a search could use. */
    private static final Pattern ONLY_CLOSERS = Pattern.compile("[\\s})\\];,]*");

    static final int MAX_SIGNATURE_CHARS = 200;

    private DeclarationChunks() {
    }

    static ChunkResult build(String filePath, String language, String[] lines, List<Declaration> declarations) {
        List<CodeChunk> chunks = new ArrayList<>();
        boolean[] inFunction = new boolean[lines.length + 2];
        for (Declaration d : declarations) {
            if (d.isType()) {
                chunks.add(typeChunk(filePath, language, d, declarations));
            } else {
                LineChunker.addWindows(chunks, filePath, language, "METHOD", d.qualifiedName(), lines,
                        d.startLine(), d.endLine());
                for (int line = d.startLine(); line <= d.endLine(); line++) {
                    inFunction[line] = true;
                }
            }
        }
        addGaps(chunks, filePath, language, lines, declarations, inFunction);
        chunks.sort(Comparator.comparingInt(CodeChunk::startLine).thenComparing(c -> rank(c.chunkType())));
        return new ChunkResult(chunks, symbols(filePath, declarations));
    }

    /**
     * Symbols named as Java's are, so the same look-ups work: a type by its qualified name, a member by its simple
     * name with the qualified type as parent. A function outside any type is a FUNCTION, so an answer does not call
     * it a method. An anonymous default export has no name anyone would ask for.
     */
    static List<SymbolEntry> symbols(String filePath, List<Declaration> declarations) {
        List<SymbolEntry> symbols = new ArrayList<>();
        for (Declaration d : declarations) {
            if ("default".equals(d.name())) {
                continue;
            }
            if (d.isType()) {
                symbols.add(new SymbolEntry(d.qualifiedName(), d.kind(), d.parentName(), filePath, d.line(),
                        d.signature()));
            } else {
                symbols.add(new SymbolEntry(d.name(), d.parentName() == null ? "FUNCTION" : "METHOD",
                        d.parentName(), filePath, d.line(), d.signature()));
                for (String alias : d.aliases()) {
                    int dot = alias.lastIndexOf('.');
                    symbols.add(new SymbolEntry(alias.substring(dot + 1), "METHOD", alias.substring(0, dot), filePath,
                            d.line(), d.signature()));
                }
            }
        }
        return symbols;
    }

    private static int rank(String chunkType) {
        return switch (chunkType) {
            case "TYPE" -> 0;
            case "METHOD" -> 1;
            default -> 2;
        };
    }

    private static CodeChunk typeChunk(String filePath, String language, Declaration type, List<Declaration> all) {
        StringBuilder sb = new StringBuilder()
                .append(type.kind()).append(' ').append(type.qualifiedName())
                .append(" (").append(filePath).append(")\n");
        if (!type.annotations().isEmpty()) {
            sb.append("Annotations: ").append(String.join(" ", type.annotations())).append('\n');
        }
        sb.append("Declaration: ").append(type.signature()).append('\n');
        List<String> methods = new ArrayList<>();
        for (Declaration d : all) {
            if (!d.isType() && type.qualifiedName().equals(d.parentName())) {
                methods.add(d.signature());
            }
        }
        if (!methods.isEmpty()) {
            sb.append("Methods:\n");
            methods.forEach(m -> sb.append("  ").append(m).append('\n'));
        }
        return new CodeChunk(filePath, language, "TYPE", type.qualifiedName(), type.startLine(),
                type.headerEndLine(), sb.toString());
    }

    /** Runs of lines outside every function, split where the innermost enclosing type changes. */
    private static void addGaps(List<CodeChunk> out, String filePath, String language, String[] lines,
                                List<Declaration> declarations, boolean[] inFunction) {
        String[] owners = owners(lines.length, declarations);
        int start = -1;
        String owner = null;
        for (int line = 1; line <= lines.length + 1; line++) {
            boolean gap = line <= lines.length && !inFunction[line];
            String lineOwner = gap ? owners[line] : null;
            if (start > 0 && (!gap || !Objects.equals(lineOwner, owner))) {
                addGap(out, filePath, language, lines, owner, start, line - 1);
                start = -1;
            }
            if (gap && start < 0) {
                start = line;
                owner = lineOwner;
            }
        }
    }

    private static void addGap(List<CodeChunk> out, String filePath, String language, String[] lines, String owner,
                               int start, int end) {
        if (!ONLY_CLOSERS.matcher(LineChunker.join(lines, start, end)).matches()) {
            LineChunker.addWindows(out, filePath, language, "LINES", owner, lines, start, end);
        }
    }

    /**
     * For each line, the innermost type whose lines include it (null at the top level). Types are painted in start
     * order, so a nested type, which starts later, overwrites its outer type.
     */
    private static String[] owners(int lineCount, List<Declaration> declarations) {
        String[] owners = new String[lineCount + 2];
        declarations.stream().filter(Declaration::isType)
                .sorted(Comparator.comparingInt(Declaration::startLine))
                .forEach(t -> {
                    for (int line = t.startLine(); line <= Math.min(t.endLine(), lineCount); line++) {
                        owners[line] = t.qualifiedName();
                    }
                });
        return owners;
    }

    /**
     * Offset of the first character of each line, 1-based, splitting exactly where {@code source.split("\\R")} does
     * ({@code \r\n} is one break), so line numbers match {@link LineChunker}'s.
     */
    static int[] lineStarts(String source, int lineCount) {
        int[] starts = new int[lineCount + 2];
        int line = 1;
        starts[1] = 0;
        for (int i = 0; i < source.length() && line < lineCount; i++) {
            char c = source.charAt(i);
            if (c == '\r' && i + 1 < source.length() && source.charAt(i + 1) == '\n') {
                i++;
                starts[++line] = i + 1;
            } else if (isLineBreak(c)) {
                starts[++line] = i + 1;
            }
        }
        starts[lineCount + 1] = source.length() + 1;
        return starts;
    }

    static boolean isLineBreak(char c) {
        return c == '\n' || c == '\r' || c == '\u000B' || c == '\u000C' || c == '\u0085' || c == ' '
                || c == ' ';
    }

    /** A declaration header on one line: whitespace collapsed, capped at {@link #MAX_SIGNATURE_CHARS}. */
    static String signature(String text) {
        String s = text.replaceAll("\\s+", " ").strip();
        return s.length() > MAX_SIGNATURE_CHARS ? s.substring(0, MAX_SIGNATURE_CHARS) : s;
    }
}
