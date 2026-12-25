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

    static final String SEARCH_SQL = """
            SELECT c.file_path, c.start_line, c.end_line, c.symbol_name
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
