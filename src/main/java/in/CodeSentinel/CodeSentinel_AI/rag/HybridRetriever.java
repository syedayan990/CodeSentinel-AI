
package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.indexing.ChunkEmbedder;
import in.CodeSentinel.CodeSentinel_AI.optimize.ParallelRetrieval;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

    /**
     * Exact identifier lookup. Rank 1: symbol equals the identifier ("Type" or
     * "Type.member"); rank 2: symbol ends with ".identifier" (member or nested type);
     * rank 3: file path contains a package path fragment. Same repository and
     * owner filters as the other queries; identifiers are bound as text[] values.
     */
    static final String IDENTIFIER_SQL = """
            SELECT c.id, c.file_path, c.symbol_name, c.chunk_type, c.start_line, c.end_line,
                   c.content, c.commit_sha, m.ident, m.match_rank
            FROM code_chunks c
            JOIN repos r ON r.id = c.repo_id
            CROSS JOIN LATERAL (
                SELECT i.ident,
                       CASE WHEN c.symbol_name = i.ident THEN 1 ELSE 2 END AS match_rank
                FROM unnest(?::text[]) AS i(ident)
                WHERE c.symbol_name = i.ident
                   OR right(c.symbol_name, char_length(i.ident) + 1) = '.' || i.ident
                UNION ALL
                SELECT p.frag, 3
                FROM unnest(?::text[]) AS p(frag)
                WHERE strpos('/' || lower(c.file_path), p.frag) > 0
            ) AS m
            WHERE c.repo_id = ?
              AND r.user_id = ?
            ORDER BY m.match_rank, (c.chunk_type = 'TYPE'), c.file_path, c.start_line
            LIMIT ?
            """;

    static final int IDENTIFIER_FETCH_LIMIT = 50;

    /** An identifier matching more distinct symbols than this is ambiguous and is not pinned. */
    static final int MAX_PINNABLE_SYMBOLS = 3;

    private static final RowMapper<Hit> HIT_MAPPER = (rs, rowNum) -> new Hit(
            mapChunk(rs),
            rs.getDouble("score")
    );

    private static final RowMapper<IdentifierHit> IDENTIFIER_MAPPER = (rs, rowNum) -> new IdentifierHit(
            mapChunk(rs),
            rs.getString("ident"),
            rs.getInt("match_rank")
    );

    private static RetrievedChunk mapChunk(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new RetrievedChunk(
                rs.getLong("id"),
                rs.getString("file_path"),
                rs.getString("symbol_name"),
                rs.getString("chunk_type"),
                rs.getInt("start_line"),
                rs.getInt("end_line"),
                rs.getString("content"),
                rs.getString("commit_sha")
        );
    }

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
        requireValidVector(questionVector);

        // Explicitly use relaxed-order iterative HNSW scanning
        // within this transaction only.
        jdbc.execute("SET LOCAL hnsw.iterative_scan = relaxed_order");

        List<Hit> vectorHits = vectorCandidates(userId, repoId, questionVector);
        List<Hit> keywordHits = keywordCandidates(userId, repoId, question);

        QuestionIdentifiers identifiers = QuestionIdentifiers.parse(question);

        List<IdentifierHit> identifierHits = identifiers.isEmpty()
                ? List.of()
                : queryIdentifiers(identifiers, repoId, userId);

        return fuse(vectorHits, keywordHits, identifierHits);
    }

    // ---- Part 10: safe parallel retrieval ----

    /**
     * The keyword and identifier queries of one question, started before the embedding call (they need only the
     * question text). Each runs on a bounded slot of {@link ParallelRetrieval}; a query that gets no slot runs on the
     * request thread in {@link #awaitLexical}. Same SQL and the same repository / owner filters as {@link #retrieve}.
     */
    public LexicalPrefetch startLexical(ParallelRetrieval parallel, Long userId, Long repoId, String question) {
        QuestionIdentifiers identifiers = QuestionIdentifiers.parse(question);
        return new LexicalPrefetch(
                parallel.start(() -> keywordCandidates(userId, repoId, question)),
                identifiers.isEmpty()
                        ? ParallelRetrieval.Prefetch.done(List.of())
                        : parallel.start(() -> queryIdentifiers(identifiers, repoId, userId)));
    }

    /**
     * Waits for the prefetched lexical results. Called OUTSIDE any transaction, so the request thread never holds a
     * pooled connection while background queries wait for one: no pool starvation, whatever the load.
     */
    public LexicalResults awaitLexical(LexicalPrefetch prefetch) {
        return new LexicalResults(prefetch.keyword.await(), prefetch.identifiers.await());
    }

    /**
     * {@link #retrieve(Long, Long, String, float[])} with the lexical half already done: only the vector query runs
     * here (same transaction-scoped HNSW setting), then everything is fused exactly as {@code retrieve} fuses it.
     */
    @Transactional(readOnly = true)
    public RetrievalResult retrieveWithLexical(Long userId, Long repoId, float[] questionVector,
                                               LexicalResults lexical) {
        requireValidVector(questionVector);
        jdbc.execute("SET LOCAL hnsw.iterative_scan = relaxed_order");
        List<Hit> vectorHits = vectorCandidates(userId, repoId, questionVector);
        return fuse(vectorHits, lexical.keyword, lexical.identifiers);
    }

    /** Lexical queries in flight; {@link #cancel()} when the answer came from elsewhere (a cache hit). */
    public static final class LexicalPrefetch {
        private final ParallelRetrieval.Prefetch<List<Hit>> keyword;
        private final ParallelRetrieval.Prefetch<List<IdentifierHit>> identifiers;

        private LexicalPrefetch(ParallelRetrieval.Prefetch<List<Hit>> keyword,
                                ParallelRetrieval.Prefetch<List<IdentifierHit>> identifiers) {
            this.keyword = keyword;
            this.identifiers = identifiers;
        }

        public void cancel() {
            keyword.cancel();
            identifiers.cancel();
        }
    }

    /** Finished lexical results, ready for {@link #retrieveWithLexical}. */
    public static final class LexicalResults {
        private final List<Hit> keyword;
        private final List<IdentifierHit> identifiers;

        private LexicalResults(List<Hit> keyword, List<IdentifierHit> identifiers) {
            this.keyword = keyword;
            this.identifiers = identifiers;
        }
    }

    /** Reciprocal-rank fusion of the three ranked lists (shared by both retrieve paths, unchanged logic). */
    private RetrievalResult fuse(List<Hit> vectorHits, List<Hit> keywordHits, List<IdentifierHit> identifierHits) {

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

        // Fuse identifier results as a third ranked list (one rank per distinct chunk).
        List<RetrievedChunk> identifierChunks = distinctChunks(identifierHits);
        for (int i = 0; i < identifierChunks.size(); i++) {
            RetrievedChunk chunk = identifierChunks.get(i);
            Fused fusedChunk = fused.computeIfAbsent(chunk.id(), id -> new Fused(chunk));
            fusedChunk.score += 1.0 / (props.rrfK() + i + 1);
        }

        // Unambiguous exact identifier matches go first so the requested
        // class/method is excerpt [1]; RRF orders everything else.
        List<Long> pinned = pinnedChunkIds(identifierHits);

        List<Fused> ordered = new ArrayList<>();
        for (Long id : pinned) {
            ordered.add(fused.get(id));
        }
        fused.values().stream()
                .filter(f -> !pinned.contains(f.chunk.id()))
                .sorted(Comparator.comparingDouble((Fused f) -> f.score).reversed())
                .forEach(ordered::add);

        List<ScoredChunk> top = ordered.stream()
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
                bestDistance,
                identifierChunks.size()
        );
    }

    // ---- single-signal paths (production SQL; used by retrieve and by the benchmark) ----

    private static void requireValidVector(float[] questionVector) {
        // Same constant the indexer enforces for stored embeddings (vector(1536) in V3).
        if (questionVector == null || questionVector.length != ChunkEmbedder.DIMENSIONS) {
            throw new IllegalArgumentException(
                    "Question embedding must contain exactly "
                            + ChunkEmbedder.DIMENSIONS + " dimensions."
            );
        }

        for (float value : questionVector) {
            if (!Float.isFinite(value)) {
                throw new IllegalArgumentException(
                        "Question embedding contains a non-finite value."
                );
            }
        }
    }

    /** Vector candidates, ordered by exact distance (the RRF rank order). */
    private List<Hit> vectorCandidates(Long userId, Long repoId, float[] questionVector) {

        String vector = VectorLiteral.of(questionVector);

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
        return vectorHits;
    }

    /** Keyword candidates in ts_rank_cd order; empty when the question has no usable terms. */
    private List<Hit> keywordCandidates(Long userId, Long repoId, String question) {

        String tsQuery = keywordQueryBuilder.build(question);

        return tsQuery == null
                ? List.of()
                : jdbc.query(
                KEYWORD_SQL,
                HIT_MAPPER,
                tsQuery,
                repoId,
                userId,
                props.keywordTopK()
        );
    }

    /**
     * Vector search alone (benchmark comparison): the production vector query, its
     * repository/owner filters and its top-k, without keyword/identifier fusion.
     * Score = cosine distance.
     */
    @Transactional(readOnly = true)
    List<ScoredChunk> vectorOnly(Long userId, Long repoId, float[] questionVector) {
        requireValidVector(questionVector);
        jdbc.execute("SET LOCAL hnsw.iterative_scan = relaxed_order");
        return vectorCandidates(userId, repoId, questionVector).stream()
                .map(h -> new ScoredChunk(h.chunk(), 0.0, h.score(), null))
                .toList();
    }

    /**
     * Keyword search alone (benchmark comparison): the production keyword query, its
     * repository/owner filters and its top-k. keywordRank = 1-based position.
     */
    @Transactional(readOnly = true)
    List<ScoredChunk> keywordOnly(Long userId, Long repoId, String question) {
        List<Hit> hits = keywordCandidates(userId, repoId, question);
        List<ScoredChunk> out = new ArrayList<>(hits.size());
        for (int i = 0; i < hits.size(); i++) {
            out.add(new ScoredChunk(hits.get(i).chunk(), 0.0, null, (double) (i + 1)));
        }
        return out;
    }

    // ---- repository-scoped evidence for the not-found gate (R3/R4) ----------------------

    static final String EVIDENCE_TOTAL_SQL = """
            SELECT count(*)
            FROM code_chunks c
            JOIN repos r ON r.id = c.repo_id
            WHERE c.repo_id = ? AND r.user_id = ?
            """;

    static final String EVIDENCE_FREQUENCY_SQL = """
            SELECT count(*)
            FROM code_chunks c
            JOIN repos r ON r.id = c.repo_id
            WHERE c.repo_id = ? AND r.user_id = ?
              AND c.search_tsv @@ to_tsquery('simple', ?)
            """;

    static final String EVIDENCE_COVERAGE_SQL = """
            SELECT coalesce(max(x.n), 0)
            FROM (
                SELECT c.id, count(*) AS n
                FROM code_chunks c
                JOIN repos r ON r.id = c.repo_id
                CROSS JOIN unnest(?::text[]) AS w(q)
                WHERE c.repo_id = ? AND r.user_id = ?
                  AND c.search_tsv @@ to_tsquery('simple', w.q)
                GROUP BY c.id
            ) AS x
            """;

    /**
     * Counts for {@link NotFoundGate} R3/R4, restricted to the authorized repository and
     * owner (same filters as retrieval). Queries run lazily, only for what the gate asks;
     * tsquery terms come from {@link QueryTerms} (lower-case alphanumerics only) and are
     * always bound as parameters.
     */
    NotFoundGate.EvidenceSource evidenceSource(Long userId, Long repoId) {
        return new NotFoundGate.EvidenceSource() {

            private Integer total;

            @Override
            public int totalChunks() {
                if (total == null) {
                    Integer n = jdbc.queryForObject(EVIDENCE_TOTAL_SQL, Integer.class, repoId, userId);
                    total = n == null ? 0 : n;
                }
                return total;
            }

            @Override
            public int literalFrequency(QueryTerms.Literal literal) {
                return frequency(literal.tsQuery());
            }

            @Override
            public int wordFrequency(QueryTerms.ContentWord word) {
                return frequency(word.tsQuery());
            }

            @Override
            public int bestChunkCoverage(List<QueryTerms.ContentWord> words) {
                if (words.isEmpty()) {
                    return 0;
                }
                Integer n = jdbc.query(EVIDENCE_COVERAGE_SQL, ps -> {
                    ps.setArray(1, ps.getConnection().createArrayOf("text",
                            words.stream().map(QueryTerms.ContentWord::tsQuery).toArray()));
                    ps.setLong(2, repoId);
                    ps.setLong(3, userId);
                }, rs -> rs.next() ? rs.getInt(1) : 0);
                return n == null ? 0 : n;
            }

            private int frequency(String tsQuery) {
                if (tsQuery == null || tsQuery.isBlank()) {
                    return 0;
                }
                Integer n = jdbc.queryForObject(EVIDENCE_FREQUENCY_SQL, Integer.class, repoId, userId, tsQuery);
                return n == null ? 0 : n;
            }
        };
    }

    private List<IdentifierHit> queryIdentifiers(
            QuestionIdentifiers identifiers,
            Long repoId,
            Long userId
    ) {
        return jdbc.query(
                IDENTIFIER_SQL,
                ps -> {
                    ps.setArray(1, ps.getConnection().createArrayOf("text", identifiers.symbols().toArray()));
                    ps.setArray(2, ps.getConnection().createArrayOf("text", identifiers.pathFragments().toArray()));
                    ps.setLong(3, repoId);
                    ps.setLong(4, userId);
                    ps.setInt(5, IDENTIFIER_FETCH_LIMIT);
                },
                IDENTIFIER_MAPPER
        );
    }

    private static List<RetrievedChunk> distinctChunks(List<IdentifierHit> hits) {
        Map<Long, RetrievedChunk> byId = new LinkedHashMap<>();
        for (IdentifierHit hit : hits) {
            byId.putIfAbsent(hit.chunk().id(), hit.chunk());
        }
        return new ArrayList<>(byId.values());
    }

    /**
     * Chunks to place first: symbol matches (rank 1-2) for identifiers that resolve
     * to at most {@link #MAX_PINNABLE_SYMBOLS} distinct symbols, in SQL order, capped
     * at half of final-top-k so semantic context still fits.
     */
    private List<Long> pinnedChunkIds(List<IdentifierHit> hits) {

        Map<String, Set<String>> symbolsPerIdent = new HashMap<>();
        for (IdentifierHit hit : hits) {
            if (hit.matchRank() <= 2) {
                symbolsPerIdent.computeIfAbsent(hit.ident(), k -> new HashSet<>())
                        .add(hit.chunk().symbolName());
            }
        }

        int cap = Math.max(1, (props.finalTopK() + 1) / 2);
        List<Long> pinned = new ArrayList<>();

        for (IdentifierHit hit : hits) {
            if (pinned.size() >= cap) {
                break;
            }
            Set<String> symbols = symbolsPerIdent.get(hit.ident());
            if (hit.matchRank() <= 2
                    && symbols != null
                    && symbols.size() <= MAX_PINNABLE_SYMBOLS
                    && !pinned.contains(hit.chunk().id())) {
                pinned.add(hit.chunk().id());
            }
        }

        return pinned;
    }

    private record Hit(RetrievedChunk chunk, double score) {
    }

    private record IdentifierHit(RetrievedChunk chunk, String ident, int matchRank) {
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
