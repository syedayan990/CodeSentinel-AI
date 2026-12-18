
package in.CodeSentinel.CodeSentinel_AI.indexing.chunking;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.Position;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;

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

            chunks.add(new CodeChunk(
                    filePath,
                    "java",
                    "TYPE",
                    typeName,
                    typeBegin,
                    typeEnd,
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

        if (type instanceof EnumDeclaration en) {

            sb.append("Constants: ");

            en.getEntries().forEach(c ->
                    sb.append(c.getNameAsString()).append(' ')
            );

            sb.append('\n');
        }

        List<String> fields = new ArrayList<>();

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
