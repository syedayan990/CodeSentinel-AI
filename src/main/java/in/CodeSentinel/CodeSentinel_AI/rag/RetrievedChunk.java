
package in.CodeSentinel.CodeSentinel_AI.rag;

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
