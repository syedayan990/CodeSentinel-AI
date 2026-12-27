package in.CodeSentinel.CodeSentinel_AI.indexing;

import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.ChunkResult;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.CodeChunk;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.JavaAstChunker;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.LineChunker;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.MarkdownChunker;

import java.util.List;

/**
 * Chunks one included file the way {@link IndexableFiles} classifies it: Java through {@link JavaAstChunker}
 * (TYPE / METHOD chunks and symbols, unchanged), Markdown by heading sections ({@code DOC}), everything else in line
 * windows ({@code CONFIG} or {@code LINES}). Only Java produces symbols. Chunks with blank content are dropped.
 * Shared by both indexers.
 */
public final class FileChunker {

    private final IndexableFiles policy;
    private final JavaAstChunker java;
    private final LineChunker lines = new LineChunker();
    private final MarkdownChunker markdown = new MarkdownChunker();

    public FileChunker(IndexableFiles policy, JavaAstChunker java) {
        this.policy = policy;
        this.java = java;
    }

    /** Chunks of {@code source}; empty when the path is not indexable. */
    public ChunkResult chunk(String path, String source) {
        IndexableFiles.FileKind kind = policy.classify(path).orElse(null);
        if (kind == null || source == null) {
            return new ChunkResult(List.of(), List.of());
        }
        return switch (kind.chunking()) {
            case JAVA -> java.chunk(path, source);
            case MARKDOWN -> withoutBlank(markdown.chunk(path, source, kind.language()));
            case LINES -> withoutBlank(lines.chunk(path, source, kind.language(), kind.chunkType()));
        };
    }

    private static ChunkResult withoutBlank(ChunkResult r) {
        List<CodeChunk> kept = r.chunks().stream()
                .filter(c -> c.content() != null && !c.content().isBlank())
                .toList();
        return new ChunkResult(kept, r.symbols());
    }
}
