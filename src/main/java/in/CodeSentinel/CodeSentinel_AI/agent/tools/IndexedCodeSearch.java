package in.CodeSentinel.CodeSentinel_AI.agent.tools;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Full-text search over the indexed chunks (V3 {@code code_chunks}, V4 {@code search_tsv}), returning
 * locations only: path, line range and symbol. Never chunk content; the agent reads code with readFile.
 *
 * <p>Results are restricted to the owner's repository AND to chunks indexed at {@code commitSha}, and the
 * repository's {@code last_indexed_sha} must equal it, so a search can only return the PR's base snapshot.
 * The tsquery comes from the existing {@code KeywordQueryBuilder} and is bound as a parameter.
 */
@Component
public class IndexedCodeSearch {

    /**
     * A TYPE chunk's own lines are only the declaration header (answer-policy fix issue 5), but its text is the
     * overview of the whole type (fields and member signatures). A TYPE hit therefore reports the type's extent: from
     * its header to the end of its last member chunk in the same file and commit, so a caller that reads the
     * reported range sees the code the match came from.
     */
    static final String SEARCH_SQL = """
            SELECT c.file_path, c.start_line,
                   CASE WHEN c.chunk_type = 'TYPE' AND c.symbol_name IS NOT NULL THEN
                       greatest(c.end_line, coalesce((
                           SELECT max(m.end_line)
                           FROM code_chunks m
                           WHERE m.repo_id = c.repo_id
                             AND m.file_path = c.file_path
                             AND m.commit_sha = c.commit_sha
                             AND left(m.symbol_name, char_length(c.symbol_name) + 1) = c.symbol_name || '.'
                       ), c.end_line))
                   ELSE c.end_line END AS end_line,
                   c.symbol_name
            FROM code_chunks c
            JOIN repos r ON r.id = c.repo_id
            CROSS JOIN LATERAL (SELECT to_tsquery('simple', ?) AS tsq) AS q
            WHERE c.repo_id = ?
              AND r.user_id = ?
              AND c.commit_sha = ?
              AND r.last_indexed_sha = ?
              AND c.search_tsv @@ q.tsq
            ORDER BY ts_rank_cd(c.search_tsv, q.tsq) DESC, c.file_path, c.start_line
            LIMIT ?
            """;

    public record Location(String path, int startLine, int endLine, String symbol) {
    }

    private final JdbcTemplate jdbc;

    public IndexedCodeSearch(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public List<Location> search(long userId, long repoId, String commitSha, String tsQuery, int limit) {
        return jdbc.query(SEARCH_SQL, (rs, n) -> new Location(rs.getString("file_path"), rs.getInt("start_line"),
                        rs.getInt("end_line"), rs.getString("symbol_name")),
                tsQuery, repoId, userId, commitSha, commitSha, limit);
    }
}
