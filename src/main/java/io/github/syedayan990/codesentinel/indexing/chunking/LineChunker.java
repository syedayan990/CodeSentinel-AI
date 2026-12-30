
package io.github.syedayan990.codesentinel.indexing.chunking;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

@Component
public class LineChunker {

    static final int WINDOW = 80;
    static final int OVERLAP = 15;

    public ChunkResult chunk(
            String filePath,
            String source,
            String language
    ) {
        return chunk(filePath, source, language, "LINES");
    }

    /** Line windows of the whole file with the given chunk type ({@code LINES}, {@code CONFIG}, {@code DOC}). */
    public ChunkResult chunk(
            String filePath,
            String source,
            String language,
            String chunkType
    ) {
        String[] lines = source.split("\\R", -1);

        List<CodeChunk> chunks = new ArrayList<>();

        addWindows(
                chunks,
                filePath,
                language,
                chunkType,
                null,
                lines,
                1,
                lines.length
        );

        return new ChunkResult(chunks, List.of());
    }

    static void addWindows(
            List<CodeChunk> out,
            String filePath,
            String language,
            String chunkType,
            String symbolName,
            String[] lines,
            int startLine,
            int endLine
    ) {
        int start = Math.max(1, startLine);
        int end = Math.min(lines.length, endLine);

        if (end < start) {
            return;
        }

        if (end - start + 1 <= WINDOW) {
            out.add(new CodeChunk(
                    filePath,
                    language,
                    chunkType,
                    symbolName,
                    start,
                    end,
                    join(lines, start, end)
            ));
            return;
        }

        int s = start;

        while (s <= end) {

            int e = Math.min(end, s + WINDOW - 1);

            out.add(new CodeChunk(
                    filePath,
                    language,
                    chunkType,
                    symbolName,
                    s,
                    e,
                    join(lines, s, e)
            ));

            if (e == end) {
                break;
            }

            s = e - OVERLAP + 1;
        }
    }

    static String join(String[] lines, int start, int end) {
        return String.join(
                "\n",
                Arrays.copyOfRange(lines, start - 1, end)
        );
    }
}
