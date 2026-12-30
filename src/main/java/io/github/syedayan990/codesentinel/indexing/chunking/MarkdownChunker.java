package io.github.syedayan990.codesentinel.indexing.chunking;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Splits Markdown (README and docs) into sections at {@code #}, {@code ##} and {@code ###} headings. Each section is
 * one {@code DOC} chunk; a section longer than {@link LineChunker#WINDOW} lines falls back to line windows. Headings
 * inside fenced code blocks are not section breaks. Text before the first heading is its own section; blank
 * sections are dropped. Line numbers are 1-based and refer to the original file. No symbols are produced.
 */
public final class MarkdownChunker {

    private static final Pattern HEADING = Pattern.compile("^ {0,3}#{1,3}(?:[ \\t].*)?$");
    private static final Pattern FENCE = Pattern.compile("^ {0,3}(`{3,}|~{3,}).*$");

    public ChunkResult chunk(String filePath, String source, String language) {
        String[] lines = source.split("\\R", -1);
        List<CodeChunk> chunks = new ArrayList<>();

        int sectionStart = 1;
        String openFence = null;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            var fence = FENCE.matcher(line);
            if (fence.matches()) {
                String marker = fence.group(1);
                if (openFence == null) {
                    openFence = marker;
                } else if (marker.charAt(0) == openFence.charAt(0) && marker.length() >= openFence.length()) {
                    openFence = null;
                }
                continue;
            }
            if (openFence == null && HEADING.matcher(line).matches() && i + 1 > sectionStart) {
                addSection(chunks, filePath, language, lines, sectionStart, i);   // lines sectionStart..i (1-based)
                sectionStart = i + 1;
            }
        }
        addSection(chunks, filePath, language, lines, sectionStart, lines.length);

        return new ChunkResult(chunks, List.of());
    }

    private static void addSection(List<CodeChunk> out, String filePath, String language, String[] lines,
                                   int start, int end) {
        // Trailing blank lines are not part of the section.
        while (end >= start && lines[end - 1].isBlank()) {
            end--;
        }
        if (end < start) {
            return;
        }
        boolean blank = true;
        for (int i = start; i <= end; i++) {
            if (!lines[i - 1].isBlank()) {
                blank = false;
                break;
            }
        }
        if (blank) {
            return;
        }
        LineChunker.addWindows(out, filePath, language, "DOC", null, lines, start, end);
    }
}
