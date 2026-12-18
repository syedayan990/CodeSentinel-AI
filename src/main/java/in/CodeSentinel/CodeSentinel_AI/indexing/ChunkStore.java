
package in.CodeSentinel.CodeSentinel_AI.indexing;

import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.CodeChunk;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.EmbeddedChunk;
import in.CodeSentinel.CodeSentinel_AI.indexing.chunking.SymbolEntry;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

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
