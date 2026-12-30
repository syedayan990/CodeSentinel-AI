
package io.github.syedayan990.codesentinel.indexing.chunking;

public record CodeChunk(
        String filePath,
        String language,
        String chunkType,
        String symbolName,
        int startLine,
        int endLine,
        String content
) {

    public String embeddingText() {
        StringBuilder sb = new StringBuilder();

        sb.append("File: ").append(filePath).append('\n');

        if (symbolName != null) {
            sb.append("Symbol: ").append(symbolName).append('\n');
        }

        sb.append('\n').append(content);

        return sb.toString();
    }
}
