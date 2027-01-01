package io.github.syedayan990.codesentinel.indexing.chunking;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PythonChunkerTest {

    private final PythonChunker chunker = new PythonChunker(new LineChunker());

    static String fixture(String name) {
        try (InputStream in = PythonChunkerTest.class.getResourceAsStream("/chunking/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** "TYPE Order 11-12" for each chunk, in order. */
    static List<String> outline(ChunkResult r) {
        return r.chunks().stream()
                .map(c -> c.chunkType() + " " + c.symbolName() + " " + c.startLine() + "-" + c.endLine())
                .toList();
    }

    /** "METHOD cents Order 18" for each symbol, in order. */
    static List<String> symbols(ChunkResult r) {
        return r.symbols().stream()
                .map(s -> s.kind() + " " + s.name() + " " + s.parentName() + " " + s.lineNumber())
                .toList();
    }

    /** Every symbol's line lies inside the chunk that carries its name: the TYPE header, or the function. */
    static void assertEachSymbolLiesInItsChunk(ChunkResult r) {
        assertThat(r.symbols()).isNotEmpty().allSatisfy(s -> {
            boolean type = !s.kind().equals("METHOD") && !s.kind().equals("FUNCTION");
            String name = type || s.parentName() == null ? s.name() : s.parentName() + "." + s.name();
            assertThat(r.chunks()).as(s.name()).anySatisfy(c -> {
                assertThat(c.chunkType()).isEqualTo(type ? "TYPE" : "METHOD");
                assertThat(c.symbolName()).isEqualTo(name);
                assertThat(s.lineNumber()).isBetween(c.startLine(), c.endLine());
                assertThat(s.filePath()).isEqualTo(c.filePath());
            });
        });
    }

    private ChunkResult chunk(String name) {
        return chunker.chunk("chunking/" + name, fixture(name));
    }

    @Test
    void classesAndFunctionsKeepTheirDecoratorsAndCommentsAndEveryOtherLineIsKept() {
        assertThat(outline(chunk("service.py"))).containsExactly(
                "LINES null 1-10",                 // module docstring, imports and module code
                "TYPE Order 11-12",                // @dataclass through the class line
                "LINES Order 11-16",               // class header, docstring and fields
                "METHOD Order.cents 17-21",        // the comment above it, the nested function inside it
                "METHOD Order.label 23-25",        // @property attached
                "METHOD create 28-32",             // a two-line decorator attached to an async def
                "LINES null 33-37");               // the if __name__ block
    }

    @Test
    void aDefInsideAStringIsTextAndANestedFunctionStaysInsideItsMethod() {
        ChunkResult r = chunk("service.py");

        assertThat(r.chunks()).extracting(CodeChunk::symbolName)
                .doesNotContain("not_a_function", "fake", "round_half", "Order.round_half");
        CodeChunk cents = r.chunks().stream().filter(c -> "Order.cents".equals(c.symbolName()))
                .findFirst().orElseThrow();
        assertThat(cents.content()).startsWith("    # Charged in cents").contains("def round_half(value):")
                .endsWith("return round_half(self.total * 100)");
        assertThat(r.chunks()).allSatisfy(c -> assertThat(c.language()).isEqualTo("python"));
        assertThat(r.symbols()).extracting(SymbolEntry::name).doesNotContain("not_a_function", "fake", "round_half");
    }

    @Test
    void classesMethodsAndFunctionsAreSymbolsAtTheirDeclarationLine() {
        ChunkResult r = chunk("service.py");

        assertThat(symbols(r)).containsExactly(
                "CLASS Order null 12",             // the class line, below @dataclass
                "METHOD cents Order 18",           // below its comment
                "METHOD label Order 24",
                "FUNCTION create null 30");        // below a two-line decorator
        assertThat(r.symbols().get(0).signature()).isEqualTo("class Order");
        assertThat(r.symbols().get(1).signature()).isEqualTo("def cents(self) -> int");
        assertEachSymbolLiesInItsChunk(r);
        assertThat(symbols(chunk("tabs.py"))).containsExactly(
                "CLASS Tabbed null 1", "METHOD first Tabbed 2", "METHOD second Tabbed 5");
    }

    @Test
    void theTypeChunkIsAnOverviewLikeJavas() {
        CodeChunk order = chunk("service.py").chunks().stream().filter(c -> "TYPE".equals(c.chunkType()))
                .findFirst().orElseThrow();

        assertThat(order.content()).isEqualTo("""
                CLASS Order (chunking/service.py)
                Annotations: @dataclass
                Declaration: class Order
                Methods:
                  def cents(self) -> int
                  def label(self)
                """);
    }

    @Test
    void tabsCountAsIndentation() {
        assertThat(outline(chunk("tabs.py"))).containsExactly(
                "TYPE Tabbed 1-1", "LINES Tabbed 1-1", "METHOD Tabbed.first 2-3", "METHOD Tabbed.second 5-8");
    }

    @Test
    void aFileWithoutFunctionsOrAStringThatNeverClosesGivesTodaysLineWindows() {
        String noFunctions = "CONFIG = {\"a\": 1}\nprint(CONFIG)\n";
        assertThat(chunker.chunk("c.py", noFunctions))
                .isEqualTo(new LineChunker().chunk("c.py", noFunctions, "python"));

        String unterminated = fixture("unterminated.py");
        assertThat(chunker.chunk("u.py", unterminated))
                .isEqualTo(new LineChunker().chunk("u.py", unterminated, "python"));
        assertThat(chunker.chunk("u.py", unterminated).symbols()).isEmpty();
        assertThat(chunker.chunk("c.py", noFunctions).symbols()).isEmpty();
    }

    @Test
    void anOversizedFunctionIsSplitIntoWindowsThatKeepItsName() {
        String big = "def big():\n" + "    x = 1\n".repeat(199);

        assertThat(outline(chunker.chunk("big.py", big))).containsExactly(
                "METHOD big 1-80", "METHOD big 66-145", "METHOD big 131-200");
    }

    @Test
    void chunkingTheSameFileTwiceGivesTheSameChunks() {
        assertThat(chunk("service.py")).isEqualTo(chunk("service.py"));
    }
}
