
package io.github.syedayan990.codesentinel.indexing.chunking;

import java.util.List;

public record ChunkResult(
        List<CodeChunk> chunks,
        List<SymbolEntry> symbols
) {
}
