
package in.CodeSentinel.CodeSentinel_AI.indexing;

import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.CodeChunk;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.EmbeddedChunk;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.SymbolEntry;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Repository
public class ChunkStore {

    private static final String INSERT_CHUNK = """
            INSERT INTO code_chunks (repo_id, file_path, language, chunk_type, symbol_name,
                                     start_line, end_line, content, content_hash, commit_sha,
                                     embedding_model, embedding)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::vector)
            """;

    private static final String INSERT_SYMBOL = """
            INSERT INTO symbols (repo_id, name, kind, parent_name, file_path, line_number, signature)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """;

    private final JdbcTemplate jdbc;

    public ChunkStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void replaceRepoIndex(
            Long repoId,
            String commitSha,
            String embeddingModel,
            List<EmbeddedChunk> chunks,
            List<SymbolEntry> symbols
    ) {

        // Remove previous repository index.
        jdbc.update(
                "DELETE FROM code_chunks WHERE repo_id = ?",
                repoId
        );

        jdbc.update(
                "DELETE FROM symbols WHERE repo_id = ?",
                repoId
        );

        // Insert new embedded code chunks.
        jdbc.batchUpdate(INSERT_CHUNK, chunks, 200, (ps, ec) -> {

            CodeChunk c = ec.chunk();

            ps.setLong(1, repoId);
            ps.setString(2, c.filePath());
            ps.setString(3, c.language());
            ps.setString(4, c.chunkType());
            ps.setString(5, c.symbolName());
            ps.setInt(6, c.startLine());
            ps.setInt(7, c.endLine());
            ps.setString(8, c.content());
            ps.setString(9, ec.contentHash());
            ps.setString(10, commitSha);
            ps.setString(11, embeddingModel);
            ps.setString(12, toVectorLiteral(ec.embedding()));
        });

        // Insert extracted symbols.
        jdbc.batchUpdate(INSERT_SYMBOL, symbols, 500, (ps, s) -> {

            ps.setLong(1, repoId);
            ps.setString(2, s.name());
            ps.setString(3, s.kind());
            ps.setString(4, s.parentName());
            ps.setString(5, s.filePath());
            ps.setInt(6, s.lineNumber());
            ps.setString(7, s.signature());
        });
    }

    /**
     * Part 11: Incremental update in ONE transaction.
     * <p>
     * Chunks and symbols of touchedPaths (changed, renamed or deleted files)
     * are removed. New chunks and symbols are inserted.
     * <p>
     * Unchanged files retain their existing chunks, but their commit SHA
     * is advanced to the new commit.
     * <p>
     * Readers see either the old index or the new index, never a partial mix.
     */
    @Transactional
    public void replaceFiles(
            Long repoId,
            String commitSha,
            String embeddingModel,
            List<String> touchedPaths,
            List<EmbeddedChunk> chunks,
            List<SymbolEntry> symbols
    ) {

        // Null is treated as "nothing" so a caller cannot fail halfway through the transaction.
        touchedPaths = touchedPaths == null ? List.of() : touchedPaths;
        chunks = chunks == null ? List.of() : chunks;
        symbols = symbols == null ? List.of() : symbols;

        if (!touchedPaths.isEmpty()) {

            String[] paths = touchedPaths.toArray(String[]::new);

            jdbc.update(
                    "DELETE FROM code_chunks WHERE repo_id = ? AND file_path = ANY(?)",
                    ps -> {
                        ps.setLong(1, repoId);
                        ps.setArray(
                                2,
                                ps.getConnection().createArrayOf("text", paths)
                        );
                    }
            );

            jdbc.update(
                    "DELETE FROM symbols WHERE repo_id = ? AND file_path = ANY(?)",
                    ps -> {
                        ps.setLong(1, repoId);
                        ps.setArray(
                                2,
                                ps.getConnection().createArrayOf("text", paths)
                        );
                    }
            );
        }

        // Insert replacement chunks.
        jdbc.batchUpdate(INSERT_CHUNK, chunks, 200, (ps, ec) -> {

            CodeChunk c = ec.chunk();

            ps.setLong(1, repoId);
            ps.setString(2, c.filePath());
            ps.setString(3, c.language());
            ps.setString(4, c.chunkType());
            ps.setString(5, c.symbolName());
            ps.setInt(6, c.startLine());
            ps.setInt(7, c.endLine());
            ps.setString(8, c.content());
            ps.setString(9, ec.contentHash());
            ps.setString(10, commitSha);
            ps.setString(11, embeddingModel);
            ps.setString(12, toVectorLiteral(ec.embedding()));
        });

        // Insert replacement symbols.
        jdbc.batchUpdate(INSERT_SYMBOL, symbols, 500, (ps, s) -> {

            ps.setLong(1, repoId);
            ps.setString(2, s.name());
            ps.setString(3, s.kind());
            ps.setString(4, s.parentName());
            ps.setString(5, s.filePath());
            ps.setInt(6, s.lineNumber());
            ps.setString(7, s.signature());
        });

        // Advance unchanged chunks to the new commit.
        jdbc.update(
                """
                        UPDATE code_chunks
                        SET commit_sha = ?
                        WHERE repo_id = ? AND commit_sha <> ?
                        """,
                commitSha,
                repoId,
                commitSha
        );
    }

    /**
     * Total number of distinct indexed files in a repository.
     */
    public int countIndexedFiles(Long repoId) {

        Integer count = jdbc.queryForObject(
                "SELECT count(DISTINCT file_path) FROM code_chunks WHERE repo_id = ?",
                Integer.class,
                repoId
        );

        return count == null ? 0 : count;
    }

    /**
     * Number of already-indexed files among the supplied paths.
     * <p>
     * Used by incremental indexing to calculate the final file count
     * without counting modified files twice.
     */
    public int countIndexedFiles(Long repoId, List<String> filePaths) {

        if (filePaths == null || filePaths.isEmpty()) {
            return 0;
        }

        String[] paths = filePaths.stream()
                .filter(Objects::nonNull)
                .distinct()
                .toArray(String[]::new);

        if (paths.length == 0) {
            return 0;
        }

        Integer count = jdbc.query(
                """
                        SELECT count(DISTINCT file_path)
                        FROM code_chunks
                        WHERE repo_id = ? AND file_path = ANY(?)
                        """,
                ps -> {
                    ps.setLong(1, repoId);
                    ps.setArray(
                            2,
                            ps.getConnection().createArrayOf("text", paths)
                    );
                },
                rs -> rs.next() ? rs.getInt(1) : 0
        );

        return count == null ? 0 : count;
    }

    /** Hashes per reuse query (one ANY(?) array). */
    static final int REUSE_LOOKUP_BATCH = 1000;

    /**
     * Phase J: stored embeddings that may be reused, by content hash. Only rows of THIS repository and of THIS
     * embedding model are read (never another user's or repository's vectors, never another model's). The hash is
     * of the exact text that was embedded (after index-time masking), so an equal hash means an equal input.
     * Uses idx_code_chunks_reuse (V12).
     */
    public Map<String, float[]> findReusableEmbeddings(Long repoId, String embeddingModel, Collection<String> hashes) {

        Map<String, float[]> out = new HashMap<>();
        if (repoId == null || embeddingModel == null || hashes == null || hashes.isEmpty()) {
            return out;
        }
        List<String> distinct = hashes.stream().filter(Objects::nonNull).distinct().toList();
        for (int i = 0; i < distinct.size(); i += REUSE_LOOKUP_BATCH) {
            String[] batch = distinct.subList(i, Math.min(distinct.size(), i + REUSE_LOOKUP_BATCH))
                    .toArray(String[]::new);
            jdbc.query(
                    """
                            SELECT DISTINCT ON (content_hash) content_hash, embedding::text
                            FROM code_chunks
                            WHERE repo_id = ? AND embedding_model = ? AND content_hash = ANY(?)
                            """,
                    ps -> {
                        ps.setLong(1, repoId);
                        ps.setString(2, embeddingModel);
                        ps.setArray(3, ps.getConnection().createArrayOf("text", batch));
                    },
                    rs -> {
                        float[] v = parseVector(rs.getString(2));
                        if (v != null) {
                            out.put(rs.getString(1).trim(), v);
                        }
                    }
            );
        }
        return out;
    }

    /** pgvector text form "[0.1,-2.5e-05,...]"; null when it is not a {@link ChunkEmbedder#DIMENSIONS} vector. */
    static float[] parseVector(String text) {
        if (text == null) {
            return null;
        }
        String t = text.trim();
        if (t.length() < 2 || t.charAt(0) != '[' || t.charAt(t.length() - 1) != ']') {
            return null;
        }
        String[] parts = t.substring(1, t.length() - 1).split(",");
        if (parts.length != ChunkEmbedder.DIMENSIONS) {
            return null;
        }
        float[] v = new float[parts.length];
        try {
            for (int i = 0; i < parts.length; i++) {
                v[i] = Float.parseFloat(parts[i].trim());
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return v;
    }

    static String toVectorLiteral(float[] v) {

        StringBuilder sb = new StringBuilder(v.length * 10)
                .append('[');

        for (int i = 0; i < v.length; i++) {

            if (i > 0) {
                sb.append(',');
            }

            sb.append(v[i]);
        }

        return sb.append(']').toString();
    }
}