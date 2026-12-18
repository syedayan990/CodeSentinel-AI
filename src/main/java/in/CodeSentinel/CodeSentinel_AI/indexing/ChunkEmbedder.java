
package in.CodeSentinel.CodeSentinel_AI.indexing;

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

    public List<EmbeddedChunk> embedAll(List<CodeChunk> chunks) {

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

    private static String sha256(String text) {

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
