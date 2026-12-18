
package in.CodeSentinel.CodeSentinel_AI.rag;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class HybridRetriever {

    private static final String VECTOR_SQL = """
            SELECT c.id, c.file_path, c.symbol_name, c.chunk_type, c.start_line, c.end_line,
                   c.content, c.commit_sha, c.embedding <=> ?::vector AS score
            FROM code_chunks c
            JOIN repos r ON r.id = c.repo_id
            WHERE c.repo_id = ? AND r.user_id = ?
            ORDER BY c.embedding <=> ?::vector
            LIMIT ?
            """;

    private static final String KEYWORD_SQL = """
            SELECT c.id, c.file_path, c.symbol_name, c.chunk_type, c.start_line, c.end_line,
                   c.content, c.commit_sha, ts_rank_cd(c.search_tsv, q.tsq) AS score
            FROM code_chunks c
            JOIN repos r ON r.id = c.repo_id
            CROSS JOIN LATERAL (
                SELECT to_tsquery('simple', ?) AS tsq
            ) AS q
            WHERE c.repo_id = ?
              AND r.user_id = ?
              AND c.search_tsv @@ q.tsq
            ORDER BY score DESC
            LIMIT ?
            """;

    private static final RowMapper<Hit> HIT_MAPPER = (rs, rowNum) -> new Hit(
            new RetrievedChunk(
                    rs.getLong("id"),
                    rs.getString("file_path"),
                    rs.getString("symbol_name"),
                    rs.getString("chunk_type"),
                    rs.getInt("start_line"),
                    rs.getInt("end_line"),
                    rs.getString("content"),
                    rs.getString("commit_sha")
            ),
            rs.getDouble("score")
    );

    private final JdbcTemplate jdbc;
    private final KeywordQueryBuilder keywordQueryBuilder;
    private final RagProperties props;

    public HybridRetriever(
            JdbcTemplate jdbc,
            KeywordQueryBuilder keywordQueryBuilder,
            RagProperties props
    ) {
        this.jdbc = jdbc;
        this.keywordQueryBuilder = keywordQueryBuilder;
        this.props = props;
    }

    @Transactional(readOnly = true)
    public RetrievalResult retrieve(
            Long userId,
            Long repoId,
            String question,
            float[] questionVector
    ) {
        if (questionVector == null || questionVector.length != 1536) {
            throw new IllegalArgumentException(
                    "Question embedding must contain exactly 1536 dimensions."
            );
        }

        for (float value : questionVector) {
            if (!Float.isFinite(value)) {
                throw new IllegalArgumentException(
                        "Question embedding contains a non-finite value."
                );
            }
        }

        String vector = VectorLiteral.of(questionVector);

        // Explicitly use relaxed-order iterative HNSW scanning
        // within this transaction only.
        jdbc.execute("SET LOCAL hnsw.iterative_scan = relaxed_order");

        List<Hit> vectorHits = new ArrayList<>(
                jdbc.query(
                        VECTOR_SQL,
                        HIT_MAPPER,
                        vector,
                        repoId,
                        userId,
                        vector,
                        props.vectorTopK()
                )
        );

        // Restore exact distance ordering for RRF rank assignment.
        vectorHits.sort(Comparator.comparingDouble(Hit::score));

        String tsQuery = keywordQueryBuilder.build(question);

        List<Hit> keywordHits = tsQuery == null
                ? List.of()
                : jdbc.query(
                KEYWORD_SQL,
                HIT_MAPPER,
                tsQuery,
                repoId,
                userId,
                props.keywordTopK()
        );

        Map<Long, Fused> fused = new LinkedHashMap<>();

        // Fuse vector results using reciprocal rank.
        for (int i = 0; i < vectorHits.size(); i++) {
            Hit hit = vectorHits.get(i);

            Fused fusedChunk = fused.computeIfAbsent(
                    hit.chunk().id(),
                    id -> new Fused(hit.chunk())
            );

            fusedChunk.score += 1.0 / (props.rrfK() + i + 1);
            fusedChunk.vectorDistance = hit.score();
        }

        // Fuse keyword results using reciprocal rank.
        for (int i = 0; i < keywordHits.size(); i++) {
            Hit hit = keywordHits.get(i);

            Fused fusedChunk = fused.computeIfAbsent(
                    hit.chunk().id(),
                    id -> new Fused(hit.chunk())
            );

            fusedChunk.score += 1.0 / (props.rrfK() + i + 1);

            // Store ordinal rank, not ts_rank_cd relevance score.
            fusedChunk.keywordRank = (double) (i + 1);
        }

        List<ScoredChunk> top = fused.values().stream()
                .sorted(
                        Comparator.comparingDouble(
                                (Fused f) -> f.score
                        ).reversed()
                )
                .limit(props.finalTopK())
                .map(f -> new ScoredChunk(
                        f.chunk,
                        f.score,
                        f.vectorDistance,
                        f.keywordRank
                ))
                .toList();

        Double bestDistance = vectorHits.isEmpty()
                ? null
                : vectorHits.get(0).score();

        return new RetrievalResult(
                top,
                vectorHits.size(),
                keywordHits.size(),
                bestDistance
        );
    }

    private record Hit(RetrievedChunk chunk, double score) {
    }

    private static final class Fused {

        private final RetrievedChunk chunk;
        private double score;
        private Double vectorDistance;
        private Double keywordRank;

        private Fused(RetrievedChunk chunk) {
            this.chunk = chunk;
        }
    }
}
