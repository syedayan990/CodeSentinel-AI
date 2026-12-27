package in.CodeSentinel.CodeSentinel_AI.indexing.chunking;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** AI/RAG fix issue 2: README and docs are split by #, ## and ### headings. */
class MarkdownChunkerTest {

    private final MarkdownChunker chunker = new MarkdownChunker();

    @Test
    void splitsAtHeadingsKeepingOriginalLineNumbers() {
        String md = String.join("\n",
                "Intro line before any heading",   // 1
                "",                                // 2
                "# Title",                         // 3
                "Some text.",                      // 4
                "",                                // 5
                "## Setup",                        // 6
                "Run `./mvnw spring-boot:run`.",   // 7
                "### Database",                    // 8
                "Uses PostgreSQL.",                // 9
                "#### Deep heading stays inside",  // 10
                "more",                            // 11
                "");

        List<CodeChunk> chunks = chunker.chunk("README.md", md, "markdown").chunks();

        assertThat(chunks).extracting(CodeChunk::startLine, CodeChunk::endLine).containsExactly(
                org.assertj.core.groups.Tuple.tuple(1, 1),
                org.assertj.core.groups.Tuple.tuple(3, 4),
                org.assertj.core.groups.Tuple.tuple(6, 7),
                org.assertj.core.groups.Tuple.tuple(8, 11));
        assertThat(chunks).allSatisfy(c -> {
            assertThat(c.chunkType()).isEqualTo("DOC");
            assertThat(c.language()).isEqualTo("markdown");
            assertThat(c.filePath()).isEqualTo("README.md");
            assertThat(c.symbolName()).isNull();
        });
        assertThat(chunks.get(2).content()).isEqualTo("## Setup\nRun `./mvnw spring-boot:run`.");
    }

    @Test
    void headingsInsideFencedCodeAreNotSectionBreaks() {
        String md = String.join("\n",
                "# Build",
                "```bash",
                "# not a heading, a shell comment",
                "./mvnw package",
                "```",
                "~~~",
                "## also not a heading",
                "~~~",
                "Done.");

        List<CodeChunk> chunks = chunker.chunk("docs/build.md", md, "markdown").chunks();

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).startLine()).isEqualTo(1);
        assertThat(chunks.get(0).endLine()).isEqualTo(9);
    }

    @Test
    void aLongSectionFallsBackToLineWindows() {
        String body = IntStream.rangeClosed(1, 200).mapToObj(i -> "line " + i).collect(Collectors.joining("\n"));
        List<CodeChunk> chunks = chunker.chunk("README.md", "# Big\n" + body, "markdown").chunks();

        assertThat(chunks).hasSizeGreaterThan(1);
        assertThat(chunks.get(0).startLine()).isEqualTo(1);
        assertThat(chunks.get(0).endLine()).isEqualTo(LineChunker.WINDOW);
        assertThat(chunks.get(chunks.size() - 1).endLine()).isEqualTo(201);
        assertThat(chunks).allSatisfy(c -> assertThat(c.chunkType()).isEqualTo("DOC"));
    }

    @Test
    void blankDocumentsAndBlankSectionsProduceNoChunks() {
        assertThat(chunker.chunk("README.md", "", "markdown").chunks()).isEmpty();
        assertThat(chunker.chunk("README.md", "\n\n  \n", "markdown").chunks()).isEmpty();
        List<CodeChunk> chunks = chunker.chunk("README.md", "# A\n\n\n# B\ntext", "markdown").chunks();
        assertThat(chunks).extracting(CodeChunk::startLine).containsExactly(1, 4);
        assertThat(chunks.get(0).content()).isEqualTo("# A");
    }

    @Test
    void crlfInputKeepsLineNumbers() {
        List<CodeChunk> chunks = chunker.chunk("README.md", "# A\r\nx\r\n## B\r\ny", "markdown").chunks();
        assertThat(chunks).extracting(CodeChunk::startLine, CodeChunk::endLine).containsExactly(
                org.assertj.core.groups.Tuple.tuple(1, 2),
                org.assertj.core.groups.Tuple.tuple(3, 4));
    }
}
