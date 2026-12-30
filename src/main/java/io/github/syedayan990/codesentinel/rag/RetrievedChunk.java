
package io.github.syedayan990.codesentinel.rag;

public record RetrievedChunk(
        long id,
        String filePath,
        String symbolName,
        String chunkType,
        int startLine,
        int endLine,
        String content,
        String commitSha
) {
}
