package in.CodeSentinel.CodeSentinel_AI.indexing.chunking;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Line windows, now also used for config/build files with their own chunk type (issue 2). */
class LineChunkerTest {

    private final LineChunker chunker = new LineChunker();

    @Test
    void aShortFileIsOneChunkWithTheDefaultLinesType() {
        ChunkResult r = chunker.chunk("V1__init.sql", "CREATE TABLE a (id int);\nCREATE TABLE b (id int);", "sql");
        assertThat(r.chunks()).hasSize(1);
        CodeChunk c = r.chunks().get(0);
        assertThat(c.chunkType()).isEqualTo("LINES");
        assertThat(c.language()).isEqualTo("sql");
        assertThat(c.startLine()).isEqualTo(1);
        assertThat(c.endLine()).isEqualTo(2);
        assertThat(r.symbols()).isEmpty();
    }

    @Test
    void theChunkTypeCanBeChosen() {
        ChunkResult r = chunker.chunk("pom.xml", "<project/>", "xml", "CONFIG");
        assertThat(r.chunks()).singleElement().satisfies(c -> {
            assertThat(c.chunkType()).isEqualTo("CONFIG");
            assertThat(c.language()).isEqualTo("xml");
            assertThat(c.symbolName()).isNull();
        });
    }

    @Test
    void longFilesBecomeOverlappingWindowsCoveringEveryLine() {
        String src = IntStream.rangeClosed(1, 200).mapToObj(i -> "k" + i + ": v").collect(Collectors.joining("\n"));
        List<CodeChunk> chunks = chunker.chunk("application.yml", src, "yaml", "CONFIG").chunks();

        assertThat(chunks.get(0).startLine()).isEqualTo(1);
        assertThat(chunks.get(0).endLine()).isEqualTo(LineChunker.WINDOW);
        for (int i = 1; i < chunks.size(); i++) {
            assertThat(chunks.get(i).startLine())
                    .isEqualTo(chunks.get(i - 1).endLine() - LineChunker.OVERLAP + 1);
        }
        assertThat(chunks.get(chunks.size() - 1).endLine()).isEqualTo(200);
        assertThat(chunks.get(1).content().split("\n")[0]).isEqualTo("k" + chunks.get(1).startLine() + ": v");
    }
}
