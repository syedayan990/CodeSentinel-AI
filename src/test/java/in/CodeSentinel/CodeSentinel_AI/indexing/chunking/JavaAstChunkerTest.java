package in.CodeSentinel.CodeSentinel_AI.indexing.chunking;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** AI/RAG fix issue 5: TYPE chunks cover only the declaration header and carry a richer overview. */
class JavaAstChunkerTest {

    private final JavaAstChunker chunker = new JavaAstChunker(new LineChunker());

    private static CodeChunk type(ChunkResult r, String name) {
        return r.chunks().stream()
                .filter(c -> "TYPE".equals(c.chunkType()) && name.equals(c.symbolName()))
                .findFirst().orElseThrow();
    }

    @Test
    void controllerHeaderLinesAndOverview() {
        String src = String.join("\n",
                "package com.acme.owner;",                                   // 1
                "",                                                          // 2
                "/**",                                                       // 3
                " * Handles owner pages and searches.",                      // 4
                " * Second line of the first paragraph.",                    // 5
                " *",                                                        // 6
                " * Details that are not part of the summary.",              // 7
                " */",                                                       // 8
                "@RestController",                                           // 9
                "@RequestMapping(\"/api/owners\")",                          // 10
                "public class OwnerController",                              // 11
                "        extends BaseController",                            // 12
                "        implements Auditable, Serializable {",              // 13
                "",                                                          // 14
                "    private final OwnerRepository owners;",                 // 15
                "",                                                          // 16
                "    public String find(String lastName) {",                 // 17
                "        return \"x\";",                                     // 18
                "    }",                                                     // 19
                "}");                                                        // 20

        ChunkResult r = chunker.chunk("src/main/java/com/acme/owner/OwnerController.java", src);
        CodeChunk t = type(r, "OwnerController");

        assertThat(t.startLine()).isEqualTo(3);     // javadoc start
        assertThat(t.endLine()).isEqualTo(13);      // line with the opening brace, not the class end (20)
        assertThat(t.content())
                .contains("CLASS OwnerController (src/main/java/com/acme/owner/OwnerController.java)")
                .contains("Annotations: @RestController @RequestMapping(\"/api/owners\")")
                .contains("Javadoc: Handles owner pages and searches. Second line of the first paragraph.")
                .doesNotContain("Details that are not part of the summary")
                .contains("Extends: BaseController")
                .contains("Implements: Auditable, Serializable")
                .contains("OwnerRepository owners")
                .contains("public String find(String lastName)");

        // methods are unchanged: full range including their own lines
        CodeChunk m = r.chunks().stream().filter(c -> "METHOD".equals(c.chunkType())).findFirst().orElseThrow();
        assertThat(m.symbolName()).isEqualTo("OwnerController.find");
        assertThat(m.startLine()).isEqualTo(17);
        assertThat(m.endLine()).isEqualTo(19);

        // the symbol still records the declaration line (first annotation), inside the TYPE chunk's range
        SymbolEntry s = r.symbols().stream().filter(e -> e.name().equals("OwnerController")).findFirst().orElseThrow();
        assertThat(s.lineNumber()).isBetween(t.startLine(), t.endLine());
    }

    @Test
    void withoutJavadocOrAnnotationsTheHeaderIsTheDeclarationLine() {
        String src = "package p;\n\nclass Plain {\n  int x;\n  void a() {}\n}\n";
        CodeChunk t = type(chunker.chunk("Plain.java", src), "Plain");
        assertThat(t.startLine()).isEqualTo(3);
        assertThat(t.endLine()).isEqualTo(3);
        assertThat(t.content()).doesNotContain("Annotations:").doesNotContain("Javadoc:")
                .doesNotContain("Extends:").doesNotContain("Implements:");
    }

    @Test
    void recordComponentsAreListedAsFieldsAndBracesInsideParenthesesAreSkipped() {
        String src = String.join("\n",
                "package p;",                                                       // 1
                "@Schema(example = \"{}\")",                                        // 2
                "public record Pet(",                                               // 3
                "        @Size(groups = {A.class}) String name,",                   // 4
                "        int age",                                                  // 5
                ") implements Comparable<Pet> {",                                   // 6
                "    public int compareTo(Pet o) { return 0; }",                    // 7
                "}");
        CodeChunk t = type(chunker.chunk("Pet.java", src), "Pet");
        assertThat(t.startLine()).isEqualTo(2);
        assertThat(t.endLine()).isEqualTo(6);
        assertThat(t.content())
                .startsWith("RECORD Pet (Pet.java)")
                .contains("Implements: Comparable<Pet>")
                .contains("Fields:\n  String name\n  int age\n");
    }

    @Test
    void enumConstantsAreKept() {
        String src = "package p;\n/** Pet kinds. */\npublic enum Kind implements Labeled {\n  CAT, DOG;\n}\n";
        CodeChunk t = type(chunker.chunk("Kind.java", src), "Kind");
        assertThat(t.startLine()).isEqualTo(2);
        assertThat(t.endLine()).isEqualTo(3);
        assertThat(t.content()).contains("ENUM Kind").contains("Constants: CAT DOG")
                .contains("Javadoc: Pet kinds.").contains("Implements: Labeled");
    }

    @Test
    void theJavadocSummaryIsCappedAt400Characters() {
        String longDoc = "word ".repeat(200).trim();
        String src = "package p;\n/** " + longDoc + " */\nclass Big {\n}\n";
        CodeChunk t = type(chunker.chunk("Big.java", src), "Big");
        String line = t.content().lines().filter(l -> l.startsWith("Javadoc: ")).findFirst().orElseThrow();
        assertThat(line.length() - "Javadoc: ".length()).isEqualTo(JavaAstChunker.MAX_JAVADOC_CHARS);
    }

    @Test
    void nestedTypesGetTheirOwnHeaderRanges() {
        String src = String.join("\n",
                "package p;",               // 1
                "class Outer {",            // 2
                "  void a() {}",            // 3
                "  @Deprecated",            // 4
                "  static class Inner",     // 5
                "  {",                      // 6
                "    void b() {}",          // 7
                "  }",                      // 8
                "}");                       // 9
        ChunkResult r = chunker.chunk("Outer.java", src);
        CodeChunk outer = type(r, "Outer");
        CodeChunk inner = type(r, "Outer.Inner");
        assertThat(List.of(outer.startLine(), outer.endLine())).containsExactly(2, 2);
        assertThat(List.of(inner.startLine(), inner.endLine())).containsExactly(4, 6);
        assertThat(inner.content()).contains("Annotations: @Deprecated");
    }

    @Test
    void unparsableJavaFallsBackToLineWindows() {
        ChunkResult r = chunker.chunk("Broken.java", "class {{{ nope");
        assertThat(r.chunks()).singleElement().satisfies(c -> assertThat(c.chunkType()).isEqualTo("LINES"));
        assertThat(r.symbols()).isEmpty();
    }
}
