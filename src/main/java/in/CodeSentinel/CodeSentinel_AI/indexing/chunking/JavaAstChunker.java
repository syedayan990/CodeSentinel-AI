
package in.CodeSentinel.CodeSentinel_AI.indexing.chunking;

import com.github.javaparser.JavaParser;
import com.github.javaparser.JavaToken;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.Position;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.AnnotationExpr;

import org.springframework.stereotype.Component;

import java.util.*;

@Component
public class JavaAstChunker {

    private final JavaParser parser = new JavaParser(
            new ParserConfiguration().setLanguageLevel(
                    ParserConfiguration.LanguageLevel.JAVA_21
            )
    );

    private final LineChunker fallback;

    public JavaAstChunker(LineChunker fallback) {
        this.fallback = fallback;
    }

    public ChunkResult chunk(String filePath, String source) {

        ParseResult<CompilationUnit> result = parser.parse(source);

        if (!result.isSuccessful() || result.getResult().isEmpty()) {
            return fallback.chunk(filePath, source, "java");
        }

        CompilationUnit cu = result.getResult().get();
        String[] lines = source.split("\\R", -1);

        List<CodeChunk> chunks = new ArrayList<>();
        List<SymbolEntry> symbols = new ArrayList<>();

        for (TypeDeclaration<?> type : cu.findAll(TypeDeclaration.class)) {

            String typeName = qualifiedName(type);
            int typeBegin = line(type.getBegin());
            int typeEnd = line(type.getEnd());
            String kind = kindOf(type);

            symbols.add(new SymbolEntry(
                    typeName,
                    kind,
                    parentTypeName(type),
                    filePath,
                    typeBegin,
                    kind + " " + type.getNameAsString()
            ));

            List<String> memberSignatures = new ArrayList<>();

            for (BodyDeclaration<?> member : type.getMembers()) {

                if (member instanceof CallableDeclaration<?> callable) {

                    String signature =
                            callable.getDeclarationAsString(true, false, true);

                    memberSignatures.add(signature);

                    int begin = line(callable.getBegin());
                    int end = line(callable.getEnd());

                    int start = callable.getComment()
                            .flatMap(Node::getBegin)
                            .map(p -> p.line)
                            .orElse(begin);

                    symbols.add(new SymbolEntry(
                            callable.getNameAsString(),
                            callable.isConstructorDeclaration()
                                    ? "CONSTRUCTOR"
                                    : "METHOD",
                            typeName,
                            filePath,
                            begin,
                            signature
                    ));

                    LineChunker.addWindows(
                            chunks,
                            filePath,
                            "java",
                            "METHOD",
                            typeName + "." + callable.getNameAsString(),
                            lines,
                            start,
                            end
                    );
                }
            }

            // Issue 5: the TYPE chunk's lines are the declaration header only (first javadoc / annotation line to the
            // line with the opening brace), not the whole class; its content is the overview below.
            int headerStart = Math.min(typeBegin, type.getComment()
                    .flatMap(Node::getBegin)
                    .map(p -> p.line)
                    .orElse(typeBegin));
            int headerEnd = Math.max(headerStart, Math.min(typeEnd, headerEndLine(type, typeBegin)));

            chunks.add(new CodeChunk(
                    filePath,
                    "java",
                    "TYPE",
                    typeName,
                    headerStart,
                    headerEnd,
                    overview(
                            type,
                            typeName,
                            kind,
                            filePath,
                            memberSignatures
                    )
            ));
        }

        if (chunks.isEmpty()) {
            return fallback.chunk(filePath, source, "java");
        }

        return new ChunkResult(chunks, symbols);
    }

    private static String overview(
            TypeDeclaration<?> type,
            String typeName,
            String kind,
            String filePath,
            List<String> memberSignatures
    ) {

        StringBuilder sb = new StringBuilder();

        sb.append(kind)
                .append(' ')
                .append(typeName)
                .append(" (")
                .append(filePath)
                .append(")\n");

        // Class-level annotations with their arguments, e.g. @RequestMapping("/api/owners").
        List<String> annotations = new ArrayList<>();
        for (AnnotationExpr a : type.getAnnotations()) {
            annotations.add(oneLine(a.toString()));
        }
        if (!annotations.isEmpty()) {
            sb.append("Annotations: ").append(String.join(" ", annotations)).append('\n');
        }

        String doc = javadocSummary(type);
        if (!doc.isEmpty()) {
            sb.append("Javadoc: ").append(doc).append('\n');
        }

        List<String> extended = new ArrayList<>();
        List<String> implemented = new ArrayList<>();
        if (type instanceof ClassOrInterfaceDeclaration c) {
            c.getExtendedTypes().forEach(t -> extended.add(t.toString()));
            c.getImplementedTypes().forEach(t -> implemented.add(t.toString()));
        } else if (type instanceof EnumDeclaration e) {
            e.getImplementedTypes().forEach(t -> implemented.add(t.toString()));
        } else if (type instanceof RecordDeclaration r) {
            r.getImplementedTypes().forEach(t -> implemented.add(t.toString()));
        }
        if (!extended.isEmpty()) {
            sb.append("Extends: ").append(String.join(", ", extended)).append('\n');
        }
        if (!implemented.isEmpty()) {
            sb.append("Implements: ").append(String.join(", ", implemented)).append('\n');
        }

        if (type instanceof EnumDeclaration en) {

            sb.append("Constants: ");

            en.getEntries().forEach(c ->
                    sb.append(c.getNameAsString()).append(' ')
            );

            sb.append('\n');
        }

        List<String> fields = new ArrayList<>();

        // Record components are the record's fields.
        if (type instanceof RecordDeclaration record) {
            for (Parameter p : record.getParameters()) {
                fields.add(oneLine(p.getType().toString()) + " " + p.getNameAsString());
            }
        }

        for (FieldDeclaration f : type.getFields()) {

            f.getVariables().forEach(v ->
                    fields.add(
                            v.getTypeAsString() + " " + v.getNameAsString()
                    )
            );
        }

        if (!fields.isEmpty()) {

            sb.append("Fields:\n");

            fields.forEach(f ->
                    sb.append("  ").append(f).append('\n')
            );
        }

        if (!memberSignatures.isEmpty()) {

            sb.append("Methods:\n");

            memberSignatures.forEach(m ->
                    sb.append("  ").append(m).append('\n')
            );
        }

        return sb.toString();
    }

    /** Max characters of the javadoc summary in a TYPE overview. */
    static final int MAX_JAVADOC_CHARS = 400;

    /** First paragraph of the type's javadoc, whitespace collapsed, at most {@link #MAX_JAVADOC_CHARS}. */
    static String javadocSummary(TypeDeclaration<?> type) {
        return type.getJavadoc()
                .map(j -> j.getDescription().toText())
                .map(JavaAstChunker::firstParagraph)
                .map(JavaAstChunker::oneLine)
                .map(text -> text.length() > MAX_JAVADOC_CHARS ? text.substring(0, MAX_JAVADOC_CHARS) : text)
                .orElse("");
    }

    /** Lines up to the first blank line (line separators normalised; JavaParser joins with the platform's). */
    static String firstParagraph(String text) {
        StringBuilder out = new StringBuilder();
        for (String line : text.replace("\r\n", "\n").replace('\r', '\n').split("\n")) {
            if (line.isBlank()) {
                if (!out.isEmpty()) {
                    break;
                }
                continue;
            }
            out.append(line).append(' ');
        }
        return out.toString();
    }

    private static String oneLine(String s) {
        return s.replaceAll("\\s+", " ").strip();
    }

    /**
     * Line of the type body's opening brace: the first "{" after the type name outside parentheses (record
     * components and annotation arguments can hold braces only inside parentheses). Falls back to
     * {@code fallback} when tokens are unavailable.
     */
    static int headerEndLine(TypeDeclaration<?> type, int fallback) {
        Optional<Position> nameEnd = type.getName().getEnd();
        var tokens = type.getTokenRange();
        if (nameEnd.isEmpty() || tokens.isEmpty()) {
            return fallback;
        }
        int depth = 0;
        for (JavaToken t : tokens.get()) {
            var range = t.getRange();
            if (range.isEmpty() || !range.get().begin.isAfter(nameEnd.get())) {
                continue;
            }
            switch (t.getText()) {
                case "(" -> depth++;
                case ")" -> depth = Math.max(0, depth - 1);
                case "{" -> {
                    if (depth == 0) {
                        return range.get().begin.line;
                    }
                }
                default -> {
                }
            }
        }
        return fallback;
    }

    private static String kindOf(TypeDeclaration<?> type) {

        if (type instanceof ClassOrInterfaceDeclaration c) {
            return c.isInterface() ? "INTERFACE" : "CLASS";
        }

        if (type instanceof EnumDeclaration) {
            return "ENUM";
        }

        if (type instanceof RecordDeclaration) {
            return "RECORD";
        }

        return "ANNOTATION";
    }

    private static String qualifiedName(TypeDeclaration<?> type) {

        Deque<String> parts = new ArrayDeque<>();

        Node node = type;

        while (node != null) {

            if (node instanceof TypeDeclaration<?> td) {
                parts.addFirst(td.getNameAsString());
            }

            node = node.getParentNode().orElse(null);
        }

        return String.join(".", parts);
    }

    private static String parentTypeName(TypeDeclaration<?> type) {

        String q = qualifiedName(type);

        int idx = q.lastIndexOf('.');

        return idx < 0 ? null : q.substring(0, idx);
    }

    private static int line(Optional<Position> pos) {
        return pos.map(p -> p.line).orElse(1);
    }
}
