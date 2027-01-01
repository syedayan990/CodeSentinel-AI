package io.github.syedayan990.codesentinel.indexing;

import io.github.syedayan990.codesentinel.indexing.chunking.BraceChunker;
import io.github.syedayan990.codesentinel.indexing.chunking.ChunkResult;
import io.github.syedayan990.codesentinel.indexing.chunking.CodeChunk;
import io.github.syedayan990.codesentinel.indexing.chunking.JavaAstChunker;
import io.github.syedayan990.codesentinel.indexing.chunking.LineChunker;
import io.github.syedayan990.codesentinel.indexing.chunking.MarkdownChunker;
import io.github.syedayan990.codesentinel.indexing.chunking.PythonChunker;

import java.util.List;

/**
 * Chunks one included file the way {@link IndexableFiles} classifies it: Java through {@link JavaAstChunker}
 * (TYPE / METHOD chunks and symbols, unchanged), Python through {@link PythonChunker} and JavaScript, TypeScript and
 * Go through {@link BraceChunker} (TYPE / METHOD chunks, code between them in LINES windows), Markdown by heading
 * sections ({@code DOC}), everything else in line windows ({@code CONFIG} or {@code LINES}). Only Java produces
 * symbols. Chunks with blank content are dropped, and a
 * generated or minified Python, JavaScript, TypeScript or Go file gives no chunks
 * ({@link IndexableFiles#skipsContent}). Shared by both indexers.
 */
public final class FileChunker {

    private final IndexableFiles policy;
    private final JavaAstChunker java;
    private final LineChunker lines = new LineChunker();
    private final MarkdownChunker markdown = new MarkdownChunker();
    private final PythonChunker python = new PythonChunker(lines);
    private final BraceChunker braces = new BraceChunker(lines);

    public FileChunker(IndexableFiles policy, JavaAstChunker java) {
        this.policy = policy;
        this.java = java;
    }

    /** Chunks of {@code source}; empty when the path is not indexable. */
    public ChunkResult chunk(String path, String source) {
        IndexableFiles.FileKind kind = policy.classify(path).orElse(null);
        if (kind == null || source == null || policy.skipsContent(path, source)) {
            return new ChunkResult(List.of(), List.of());
        }
        return switch (kind.chunking()) {
            case JAVA -> java.chunk(path, source);
            case PYTHON -> withoutBlank(python.chunk(path, source));
            case BRACES -> withoutBlank(braces.chunk(path, source, kind.sourceLanguage()));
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
