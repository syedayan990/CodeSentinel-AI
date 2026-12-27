
package in.CodeSentinel.CodeSentinel_AI.indexing;

import in.CodeSentinel.CodeSentinel_AI.budget.DailyTokenLedger;
import in.CodeSentinel.CodeSentinel_AI.budget.TokenEstimates;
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
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class ChunkEmbedder {

    public static final int DIMENSIONS = 1536;

    /**
     * Phase J: version of what goes into an embedding besides the text itself (request options, text format). The
     * reuse key is {@code (repo_id, embedding_model, content_hash)}; while this stays at
     * {@link #INITIAL_EMBEDDING_FORMAT_VERSION} the hash is exactly SHA-256 of the embedded text (as before Phase J, so
     * existing rows stay reusable). Bump it when anything that changes a vector for the same text and model changes:
     * every hash then changes and nothing old is reused (one full re-embed).
     */
    public static final int EMBEDDING_FORMAT_VERSION = 1;
    static final int INITIAL_EMBEDDING_FORMAT_VERSION = 1;

    /** Conservative token estimate for budget reservations: characters / 3, rounded up (code is token-dense). */
    static final int CHARS_PER_TOKEN_ESTIMATE = 3;

    private final EmbeddingModel embeddingModel;
    private final IndexingProperties props;
    /** Phase J: stored vectors (null: no reuse). */
    private final ChunkStore store;
    private final IndexingBudget budget;

    /** Without reuse and without the indexing budget (tests). */
    public ChunkEmbedder(
            EmbeddingModel embeddingModel,
            IndexingProperties props
    ) {
        this(embeddingModel, props, null, IndexingBudget.disabled());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ChunkEmbedder(EmbeddingModel embeddingModel, IndexingProperties props, ChunkStore store,
                         IndexingBudget budget) {
        this.embeddingModel = embeddingModel;
        this.props = props;
        this.store = store;
        this.budget = budget == null ? IndexingBudget.disabled() : budget;
    }

    /**
     * One job's embedding run (Phase J): whose repository and budget, which model, and what it cost. The counters are
     * filled by {@link #embedAll(List, Run)}; numbers only, never content.
     */
    public static final class Run {
        private final Long repoId;
        private final Long userId;
        private final String model;
        private int reused;
        private int embedded;
        private long tokens;

        public Run(Long repoId, Long userId, String model) {
            this.repoId = repoId;
            this.userId = userId;
            this.model = model;
        }

        public int reused() {
            return reused;
        }

        public int embedded() {
            return embedded;
        }

        public long tokens() {
            return tokens;
        }
    }

    /**
     * Embeds the chunks after masking credentials in their content. The returned {@link EmbeddedChunk}s carry the
     * MASKED chunk, so the masked text is at once what is embedded (sent to OpenAI), what the content hash is
     * computed from, and what {@link ChunkStore} saves in {@code code_chunks.content}. Masking keeps the line count,
     * so start/end lines stay correct. No reuse and no budget (tests and callers without a repository).
     */
    public List<EmbeddedChunk> embedAll(List<CodeChunk> input) {
        return embedAll(input, null);
    }

    /**
     * Phase J: like {@link #embedAll(List)}, but a chunk whose content hash already has a vector of the same model in
     * the SAME repository reuses it, and only the misses are embedded (equal texts within the job once). Before the
     * first provider call the misses' estimated tokens are reserved on the job user's daily indexing budget; if that
     * is refused (or Redis is down) nothing is embedded and the exception propagates, so the caller never replaces
     * the previous index. The reservation is settled at the provider-reported usage (else the estimate; on a failure
     * at the full reservation). Results keep the input order.
     */
    public List<EmbeddedChunk> embedAll(List<CodeChunk> input, Run run) {

        List<CodeChunk> chunks = input.stream().map(ChunkEmbedder::masked).toList();
        List<String> texts = chunks.stream().map(CodeChunk::embeddingText).toList();
        List<String> hashes = texts.stream().map(ChunkEmbedder::contentHash).toList();

        Map<String, float[]> vectors = new HashMap<>();
        if (run != null && store != null && run.repoId != null && run.model != null && !hashes.isEmpty()) {
            vectors.putAll(store.findReusableEmbeddings(run.repoId, run.model, hashes));
        }
        int reused = 0;
        for (String h : hashes) {
            if (vectors.containsKey(h)) {
                reused++;
            }
        }

        // the misses, each distinct text once
        Map<String, String> missTexts = new LinkedHashMap<>();
        for (int i = 0; i < hashes.size(); i++) {
            if (!vectors.containsKey(hashes.get(i))) {
                missTexts.putIfAbsent(hashes.get(i), texts.get(i));
            }
        }

        long estimate = 0;
        for (String t : missTexts.values()) {
            estimate += estimateTokens(t);
        }

        DailyTokenLedger.Reservation reservation = null;
        if (!missTexts.isEmpty() && run != null && run.userId != null) {
            reservation = budget.reserve(run.userId, estimate);      // throws before any provider call
        }

        long charged = 0;
        try {
            charged = embedMisses(missTexts, vectors);
        } catch (RuntimeException e) {
            budget.settle(reservation, reservation == null ? 0 : reservation.tokens());   // pessimistic
            throw e;
        }
        if (charged <= 0) {
            charged = estimate;
        }
        budget.settle(reservation, charged);

        List<EmbeddedChunk> out = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            out.add(new EmbeddedChunk(chunks.get(i), hashes.get(i), vectors.get(hashes.get(i))));
        }
        if (run != null) {
            run.reused = reused;
            run.embedded = chunks.size() - reused;
            run.tokens = missTexts.isEmpty() ? 0 : charged;
        }
        return out;
    }

    /** Embeds the misses in batches into {@code vectors}; returns the provider-reported tokens (0 when unknown). */
    private long embedMisses(Map<String, String> missTexts, Map<String, float[]> vectors) {

        List<String> missHashes = new ArrayList<>(missTexts.keySet());
        int batch = Math.max(1, props.embedBatchSize());
        long reported = 0;
        boolean allReported = true;

        for (int i = 0; i < missHashes.size(); i += batch) {

            List<String> sliceHashes = missHashes.subList(i, Math.min(missHashes.size(), i + batch));
            List<String> texts = sliceHashes.stream().map(missTexts::get).toList();

            EmbeddingResponse response =
                    embeddingModel.embedForResponse(texts);

            List<Embedding> results = response.getResults();

            if (results.size() != texts.size()) {
                throw new IllegalStateException(
                        "Embedding count mismatch: expected "
                                + texts.size() + ", got " + results.size()
                );
            }

            for (int j = 0; j < texts.size(); j++) {

                float[] vector = results.get(j).getOutput();

                if (vector.length != DIMENSIONS) {
                    throw new IllegalStateException(
                            "Embedding dimension mismatch: expected "
                                    + DIMENSIONS + ", got " + vector.length
                    );
                }

                vectors.put(sliceHashes.get(j), vector);
            }

            long batchTokens = response.getMetadata() == null ? 0
                    : TokenEstimates.embeddingTokens(response.getMetadata().getUsage(), 0);
            if (batchTokens > 0) {
                reported += batchTokens;
            } else {
                allReported = false;
            }
        }

        return allReported ? reported : 0;
    }

    /** The reuse key's hash: SHA-256 of the embedded text, with the format version folded in once it is bumped. */
    static String contentHash(String embeddedText) {
        return contentHash(embeddedText, EMBEDDING_FORMAT_VERSION);
    }

    static String contentHash(String embeddedText, int formatVersion) {
        return formatVersion == INITIAL_EMBEDDING_FORMAT_VERSION
                ? sha256(embeddedText)
                : sha256("embedding-format-v" + formatVersion + "\n" + embeddedText);
    }

    /** Characters / 3, rounded up, at least 1. */
    static long estimateTokens(String text) {
        return Math.max(1, Math.ceilDiv((long) text.length(), CHARS_PER_TOKEN_ESTIMATE));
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
