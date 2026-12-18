
package in.CodeSentinel.CodeSentinel_AI.indexing.chunking;

import java.util.List;

public record ChunkResult(
        List<CodeChunk> chunks,
        List<SymbolEntry> symbols
) {
}
