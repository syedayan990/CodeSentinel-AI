
package io.github.syedayan990.codesentinel.indexing.chunking;

public record SymbolEntry(
        String name,
        String kind,
        String parentName,
        String filePath,
        int lineNumber,
        String signature
) {
}
