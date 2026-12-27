package in.CodeSentinel.CodeSentinel_AI.agent.tools;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Agent / MCP {@code searchCode} locations after the answer-policy fix made TYPE chunks header-only (issue 5): a TYPE
 * hit still reports the type's extent (header to the end of its last member chunk), so reading the reported range
 * shows the code the match came from. Mocked JDBC; the SQL itself is covered by the Postgres ITs.
 */
class IndexedCodeSearchTest {

    @Test
    void aTypeHitReportsTheTypeExtentOtherHitsTheirOwnLines() {
        String sql = IndexedCodeSearch.SEARCH_SQL;
        assertThat(sql)
                .contains("CASE WHEN c.chunk_type = 'TYPE' AND c.symbol_name IS NOT NULL")
                .contains("greatest(c.end_line, coalesce((")
                .contains("left(m.symbol_name, char_length(c.symbol_name) + 1) = c.symbol_name || '.'")
                .contains("m.repo_id = c.repo_id")
                .contains("m.file_path = c.file_path")
                .contains("m.commit_sha = c.commit_sha")
                .contains("ELSE c.end_line END AS end_line");
        // the owner / commit filters of the outer query are unchanged
        assertThat(sql).contains("WHERE c.repo_id = ?")
                .contains("AND r.user_id = ?")
                .contains("AND c.commit_sha = ?")
                .contains("AND r.last_indexed_sha = ?");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theReportedEndLineIsReadFromTheComputedColumn() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(eq(IndexedCodeSearch.SEARCH_SQL), any(RowMapper.class), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    RowMapper<IndexedCodeSearch.Location> mapper = inv.getArgument(1);
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getString("file_path")).thenReturn("src/main/java/o/OwnerController.java");
                    when(rs.getInt("start_line")).thenReturn(40);
                    when(rs.getInt("end_line")).thenReturn(210);   // extent computed by SQL, not the header's 44
                    when(rs.getString("symbol_name")).thenReturn("OwnerController");
                    return List.of(mapper.mapRow(rs, 0));
                });

        List<IndexedCodeSearch.Location> hits = new IndexedCodeSearch(jdbc)
                .search(7L, 10L, "a".repeat(40), "owner:*", 5);

        assertThat(hits).containsExactly(
                new IndexedCodeSearch.Location("src/main/java/o/OwnerController.java", 40, 210, "OwnerController"));
    }
}
