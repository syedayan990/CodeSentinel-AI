
package in.CodeSentinel.CodeSentinel_AI.indexing.chunking;

public record SymbolEntry(
        String name,
        String kind,
        String parentName,
        String filePath,
        int lineNumber,
        String signature
) {
}
