
package in.CodeSentinel.CodeSentinel_AI.indexing;

import in.CodeSentinel.CodeSentinel_AI.guard.SecretScanner;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.CodeChunk;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.EmbeddedChunk;

import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

@Component
public class ChunkEmbedder {

    public static final int DIMENSIONS = 1536;

    private final EmbeddingModel embeddingModel;
    private final IndexingProperties props;

    public ChunkEmbedder(
            EmbeddingModel embeddingModel,
            IndexingProperties props
    ) {
        this.embeddingModel = embeddingModel;
        this.props = props;
    }

    /**
     * Embeds the chunks after masking credentials in their content. The returned {@link EmbeddedChunk}s carry the
     * MASKED chunk, so the masked text is at once what is embedded (sent to OpenAI), what the content hash is
     * computed from, and what {@link ChunkStore} saves in {@code code_chunks.content}. Masking keeps the line count,
     * so start/end lines stay correct.
     */
    public List<EmbeddedChunk> embedAll(List<CodeChunk> input) {

        List<CodeChunk> chunks = input.stream().map(ChunkEmbedder::masked).toList();

        List<EmbeddedChunk> out = new ArrayList<>(chunks.size());

        int batch = Math.max(1, props.embedBatchSize());

        for (int i = 0; i < chunks.size(); i += batch) {

            List<CodeChunk> slice = chunks.subList(
                    i,
                    Math.min(chunks.size(), i + batch)
            );

            List<String> texts = slice.stream()
                    .map(CodeChunk::embeddingText)
                    .toList();

            EmbeddingResponse response =
                    embeddingModel.embedForResponse(texts);

            List<Embedding> results = response.getResults();

            if (results.size() != slice.size()) {
                throw new IllegalStateException(
                        "Embedding count mismatch: expected "
                                + slice.size() + ", got " + results.size()
                );
            }

            for (int j = 0; j < slice.size(); j++) {

                float[] vector = results.get(j).getOutput();

                if (vector.length != DIMENSIONS) {
                    throw new IllegalStateException(
                            "Embedding dimension mismatch: expected "
                                    + DIMENSIONS + ", got " + vector.length
                    );
                }

                out.add(new EmbeddedChunk(
                        slice.get(j),
                        sha256(texts.get(j)),
                        vector
                ));
            }
        }

        return out;
    }

    /**
     * The chunk with credentials masked by {@link SecretScanner} (the same rules the prompt and output guards use).
     * Hidden-text and injection handling stay at read time ({@code TaintTracker}), so taint labels are still raised
     * there. Returns the same instance when nothing was masked. Every rule replaces within one line (PEM blocks keep
     * their lines), so the line count cannot change; if it ever did, every non-blank line is masked instead, which
     * keeps the line numbers and never stores the original text.
     */
    static CodeChunk masked(CodeChunk c) {
        if (c == null || c.content() == null || c.content().isEmpty()) {
            return c;
        }
        String content = SecretScanner.mask(c.content());
        if (content.equals(c.content())) {
            return c;
        }
        if (lineCount(content) != lineCount(c.content())) {
            StringBuilder safe = new StringBuilder();
            String[] lines = c.content().split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                if (i > 0) {
                    safe.append('\n');
                }
                safe.append(lines[i].isBlank() ? lines[i] : SecretScanner.MASK);
            }
            content = safe.toString();
        }
        return new CodeChunk(c.filePath(), c.language(), c.chunkType(), c.symbolName(), c.startLine(), c.endLine(),
                content);
    }

    static int lineCount(String s) {
        return s.split("\\R", -1).length;
    }

    static String sha256(String text) {

        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");

            return HexFormat.of().formatHex(
                    md.digest(text.getBytes(StandardCharsets.UTF_8))
            );

        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
