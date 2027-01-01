
package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.indexing.ChunkEmbedder;
import io.github.syedayan990.codesentinel.optimize.ParallelRetrieval;
import io.github.syedayan990.codesentinel.rag.CandidateFusion.IdentifierMatch;
import io.github.syedayan990.codesentinel.rag.CandidateFusion.Scored;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class HybridRetriever {

    /*
     * Both queries break ties on c.id, so equal distances (vector) or equal ts_rank_cd scores (keyword, common
     * in real code) always come back in the same order and the same question always gets the same candidates.
     * Without it, tied rows came back in any order under concurrent load (OptimizationPostgresIT).
     * The vector tie-breaker costs nothing: a read-only EXPLAIN on a real database (924 chunks, custom and generic plan)
     * showed the repo_id filter is served by idx_code_chunks_repo_id and every chunk of the repository is sorted exactly;
     * the HNSW index is not used for this query, so a second sort key cannot take an index scan away.
     * The keyword score is cast to double precision: ts_rank_cd returns real (float4), and the JDBC driver sends a
     * statement's first executions as text ("0.6" -> 0.6) but later ones in binary (0.6f widened -> 0.6000000238...),
     * so the same query reported a different score depending on how often its connection had run it.
     */
    private static final String VECTOR_SQL = """
            SELECT c.id, c.file_path, c.symbol_name, c.chunk_type, c.start_line, c.end_line,
                   c.content, c.commit_sha, c.embedding <=> ?::vector AS score
            FROM code_chunks c
            JOIN repos r ON r.id = c.repo_id
            WHERE c.repo_id = ? AND r.user_id = ?
            ORDER BY c.embedding <=> ?::vector, c.id
            LIMIT ?
            """;

    private static final String KEYWORD_SQL = """
            SELECT c.id, c.file_path, c.symbol_name, c.chunk_type, c.start_line, c.end_line,
                   c.content, c.commit_sha, ts_rank_cd(c.search_tsv, q.tsq)::double precision AS score
            FROM code_chunks c
            JOIN repos r ON r.id = c.repo_id
            CROSS JOIN LATERAL (
                SELECT to_tsquery('simple', ?) AS tsq
            ) AS q
            WHERE c.repo_id = ?
              AND r.user_id = ?
              AND c.search_tsv @@ q.tsq
            ORDER BY score DESC, c.id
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
    static final int MAX_PINNABLE_SYMBOLS = CandidateFusion.MAX_PINNABLE_SYMBOLS;

    private static final RowMapper<Scored> HIT_MAPPER = (rs, rowNum) -> new Scored(
            mapChunk(rs),
            rs.getDouble("score")
    );

    private static final RowMapper<IdentifierMatch> IDENTIFIER_MAPPER = (rs, rowNum) -> new IdentifierMatch(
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
    /** The repository map excerpt of overview questions. */
    private final RepoMapBuilder repoMap;

    public HybridRetriever(
            JdbcTemplate jdbc,
            KeywordQueryBuilder keywordQueryBuilder,
            RagProperties props
    ) {
        this(jdbc, keywordQueryBuilder, props, new RepoMapBuilder(jdbc));
    }

    @Autowired
    public HybridRetriever(
            JdbcTemplate jdbc,
            KeywordQueryBuilder keywordQueryBuilder,
            RagProperties props,
            RepoMapBuilder repoMap
    ) {
        this.jdbc = jdbc;
        this.keywordQueryBuilder = keywordQueryBuilder;
        this.props = props;
        this.repoMap = repoMap;
    }

    @Transactional(readOnly = true)
    public RetrievalResult retrieve(
            Long userId,
            Long repoId,
            String question,
            float[] questionVector
    ) {
        return retrieve(userId, repoId, question, questionVector, question);
    }

    /**
     * Issues 8/9: retrieval on {@code retrievalQuestion} (a rewrite or a follow-up combined with its previous
     * question) while the overview decision also looks at the user's {@code originalQuestion}, so a rewrite can never
     * drop the overview path. Same SQL, filters and selection as the 4-argument form.
     */
    @Transactional(readOnly = true)
    public RetrievalResult retrieve(Long userId, Long repoId, String retrievalQuestion, float[] questionVector,
                                    String originalQuestion) {
        CandidateFusion.Channels ch = channels(userId, repoId, retrievalQuestion, questionVector);
        return fuse(ch.vector(), ch.keyword(), ch.identifier(), userId, repoId, retrievalQuestion,
                isOverview(originalQuestion, retrievalQuestion), originalQuestion);
    }

    /** Overview when the user's own question OR the retrieval text is one (shared with the not-found gate call). */
    public static boolean isOverview(String originalQuestion, String retrievalQuestion) {
        return QuestionIntent.isOverview(originalQuestion) || QuestionIntent.isOverview(retrievalQuestion);
    }

    /**
     * The three channel lists of one question before fusion, from the production SQL with the same repository and
     * owner filters and limits as {@link #retrieve}. Used by {@code retrieve} itself and by the offline fusion
     * benchmark, which records these lists once and replays {@link CandidateFusion} on them.
     */
    @Transactional(readOnly = true)
    CandidateFusion.Channels channels(Long userId, Long repoId, String question, float[] questionVector) {
        requireValidVector(questionVector);

        // Explicitly use relaxed-order iterative HNSW scanning
        // within this transaction only.
        jdbc.execute("SET LOCAL hnsw.iterative_scan = relaxed_order");

        List<Scored> vectorHits = vectorCandidates(userId, repoId, questionVector);
        List<Scored> keywordHits = keywordCandidates(userId, repoId, question);

        QuestionIdentifiers identifiers = QuestionIdentifiers.parse(question);

        List<IdentifierMatch> identifierHits = identifiers.isEmpty()
                ? List.of()
                : queryIdentifiers(identifiers, repoId, userId);

        return new CandidateFusion.Channels(vectorHits, keywordHits, identifierHits);
    }

    /**
     * The keyword and identifier queries of one question, started before the embedding call (they need only the
     * question text). Each runs on a bounded slot of {@link ParallelRetrieval}; a query that gets no slot runs on the
     * request thread in {@link #awaitLexical}. Same SQL and the same repository / owner filters as {@link #retrieve}.
     */
    public LexicalPrefetch startLexical(ParallelRetrieval parallel, Long userId, Long repoId, String question) {
        return startLexical(parallel, userId, repoId, question, question);
    }

    /** As {@link #retrieve(Long, Long, String, float[], String)}: lexical queries on the retrieval text. */
    public LexicalPrefetch startLexical(ParallelRetrieval parallel, Long userId, Long repoId, String retrievalQuestion,
                                        String originalQuestion) {
        QuestionIdentifiers identifiers = QuestionIdentifiers.parse(retrievalQuestion);
        return new LexicalPrefetch(
                parallel.start(() -> keywordCandidates(userId, repoId, retrievalQuestion)),
                identifiers.isEmpty()
                        ? ParallelRetrieval.Prefetch.done(List.of())
                        : parallel.start(() -> queryIdentifiers(identifiers, repoId, userId)),
                retrievalQuestion, isOverview(originalQuestion, retrievalQuestion), originalQuestion);
    }

    /**
     * Waits for the prefetched lexical results. Called OUTSIDE any transaction, so the request thread never holds a
     * pooled connection while background queries wait for one: no pool starvation, whatever the load.
     */
    public LexicalResults awaitLexical(LexicalPrefetch prefetch) {
        return new LexicalResults(prefetch.keyword.await(), prefetch.identifiers.await(), prefetch.question,
                prefetch.overview, prefetch.original);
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
        List<Scored> vectorHits = vectorCandidates(userId, repoId, questionVector);
        return fuse(vectorHits, lexical.keyword, lexical.identifiers, userId, repoId, lexical.question,
                lexical.overview, lexical.original);
    }

    /** Lexical queries in flight; {@link #cancel()} when the answer came from elsewhere (a cache hit). */
    public static final class LexicalPrefetch {
        private final ParallelRetrieval.Prefetch<List<Scored>> keyword;
        private final ParallelRetrieval.Prefetch<List<IdentifierMatch>> identifiers;
        private final String question;
        private final boolean overview;
        private final String original;

        private LexicalPrefetch(ParallelRetrieval.Prefetch<List<Scored>> keyword,
                                ParallelRetrieval.Prefetch<List<IdentifierMatch>> identifiers,
                                String question, boolean overview, String original) {
            this.keyword = keyword;
            this.identifiers = identifiers;
            this.question = question;
            this.overview = overview;
            this.original = original;
        }

        public void cancel() {
            keyword.cancel();
            identifiers.cancel();
        }
    }

    /** Finished lexical results, ready for {@link #retrieveWithLexical}. */
    public static final class LexicalResults {
        private final List<Scored> keyword;
        private final List<IdentifierMatch> identifiers;
        private final String question;
        private final boolean overview;
        private final String original;

        private LexicalResults(List<Scored> keyword, List<IdentifierMatch> identifiers, String question,
                               boolean overview, String original) {
            this.keyword = keyword;
            this.identifiers = identifiers;
            this.question = question;
            this.overview = overview;
            this.original = original;
        }
    }

    /**
     * Shared by both retrieve paths. {@link CandidateFusion} fuses the three channels (RRF, identifier pins) into the
     * whole candidate pool; then {@link ExcerptSelection} merges overlapping chunks, caps excerpts per file and cuts
     * to final-top-k. An overview question ({@link QuestionIntent}) first gets the repository map and the key
     * README / application / build / config / package excerpts ({@link #overviewPieces}). Deterministic: no extra
     * embedding or model call.
     */
    private RetrievalResult fuse(List<Scored> vectorHits, List<Scored> keywordHits, List<IdentifierMatch> identifierHits,
                                 Long userId, Long repoId, String question, boolean overview,
                                 String originalQuestion) {
        // An overview question gets more excerpts (app.rag.overview-final-top-k)
        int finalTopK = props.finalTopKFor(overview);
        int pool = props.vectorTopK() + props.keywordTopK() + IDENTIFIER_FETCH_LIMIT;
        RetrievalResult fused = CandidateFusion.fuse(
                new CandidateFusion.Channels(vectorHits, keywordHits, identifierHits),
                props.rrfK(), finalTopK, props.fusion(), pool);
        Set<Long> pinned = new HashSet<>(CandidateFusion.pinnedChunkIds(
                identifierHits == null ? List.of() : identifierHits, finalTopK));

        List<ScoredChunk> candidates = fused.chunks();
        if (overview) {
            List<ScoredChunk> pieces = overviewPieces(userId, repoId);
            List<ScoredChunk> combined = new ArrayList<>(pieces);
            Set<Long> seen = new HashSet<>();
            for (ScoredChunk p : pieces) {
                seen.add(p.chunk().id());
                pinned.add(p.chunk().id());     // overview pieces are kept, like identifier pins
            }
            for (ScoredChunk c : fused.chunks()) {
                if (seen.add(c.chunk().id())) {
                    combined.add(c);
                }
            }
            candidates = combined;
        }

        List<ScoredChunk> selected = ExcerptSelection.select(candidates, pinned, finalTopK, props.excerpts(), question);
        if (!overview) {
            selected = withCallees(selected, pinned, finalTopK, userId, repoId);
        }

        // A LIST / LOOKUP / GENERAL question that names a file gets that whole file, first
        String asked = originalQuestion == null ? question : originalQuestion;
        if (!overview && NamedFileExcerpt.appliesTo(RagService.shapeFor(asked, question))) {
            String names = asked.equals(question) ? asked : asked + " " + question;
            selected = NamedFileExcerpt.complete(jdbc, userId, repoId, names, selected,
                    props.maxContextCharsFor(false), finalTopK);
        }
        return new RetrievalResult(selected, fused.vectorHits(), fused.keywordHits(), fused.bestDistance(),
                fused.identifierHits(), fused.channels());
    }

    /**
     * A chunk that starts a Python, JavaScript/TypeScript or Go program by what it does: a {@code __main__} guard,
     * a FastAPI or Flask app object, a server's {@code .listen(}, Go's {@code func main}. Each signal is tied to its
     * own language, so a Python {@code def main()} is not a Go entry point. A {@code __main__} guard counts only in a
     * file named to start a program or at the repository root: a library module often has one just for a quick
     * self-test ({@code certs.py} in requests).
     */
    private static final String ENTRY_CONTENT = """
            ((c.language = 'go' AND c.chunk_type = 'METHOD' AND c.symbol_name = 'main')
                                 OR (c.language = 'python'
                                     AND ((c.content ~ '__name__\\s*==\\s*[''"]__main__'
                                           AND (strpos(c.file_path, '/') = 0
                                                OR lower(regexp_replace(c.file_path, '^.*/', ''))
                                                   IN ('__main__.py', 'main.py', 'app.py', 'cli.py', 'manage.py',
                                                       'run.py', 'wsgi.py', 'asgi.py')))
                                          OR c.content ~ '=\\s*(FastAPI|Flask)\\s*\\('))
                                 OR (c.language IN ('javascript', 'typescript')
                                     AND c.content ~ '[.]listen\\s*\\('))""";

    /** A file whose name usually starts the program: weaker than {@link #ENTRY_CONTENT}, as any folder may hold one. */
    private static final String ENTRY_NAME = """
            ((c.language = 'python'
                                  AND lower(regexp_replace(c.file_path, '^.*/', ''))
                                      IN ('manage.py', '__main__.py', 'wsgi.py', 'asgi.py', 'main.py', 'app.py'))
                                 OR (c.language IN ('javascript', 'typescript')
                                     AND (lower(regexp_replace(c.file_path, '^.*/', ''))
                                              ~ '^(server|index|main|app)[.](js|mjs|cjs|ts)$'
                                          OR c.file_path ~ '(^|/)pages/_app[.][jt]sx?$'
                                          OR c.file_path ~ '(^|/)app/layout[.][jt]sx?$')))""";

    /**
     * Overview candidates, by priority: README, the {@code @SpringBootApplication} type, the build file, the
     * application config, then one type per package (controllers, services, config first). For the other
     * languages, their project file (rank 6) and entry point (rank 7) stand in when no Maven or Gradle file and no
     * Spring application exist; a content signal comes before a file name. Types are fetched last, so a large
     * repository cannot push those rows past the fetch limit. Same repository and owner filters as every retrieval
     * query.
     */
    static final String OVERVIEW_SQL = """
            SELECT x.* FROM (
                SELECT c.id, c.file_path, c.symbol_name, c.chunk_type, c.start_line, c.end_line,
                       c.content, c.commit_sha,
                       CASE
                           WHEN c.chunk_type = 'DOC'
                                AND lower(regexp_replace(c.file_path, '^.*/', '')) LIKE 'readme%' THEN 1
                           WHEN c.chunk_type = 'TYPE' AND c.content LIKE '%@SpringBootApplication%' THEN 2
                           WHEN c.chunk_type = 'CONFIG'
                                AND lower(regexp_replace(c.file_path, '^.*/', ''))
                                    IN ('pom.xml', 'build.gradle', 'build.gradle.kts') THEN 3
                           WHEN c.chunk_type = 'CONFIG'
                                AND lower(regexp_replace(c.file_path, '^.*/', ''))
                                    ~ '^(application|bootstrap)[^/]*[.](yml|yaml|properties)$' THEN 4
                           WHEN c.chunk_type = 'TYPE' THEN 5
                           WHEN c.chunk_type = 'CONFIG'
                                AND lower(regexp_replace(c.file_path, '^.*/', ''))
                                    IN ('pyproject.toml', 'setup.cfg', 'requirements.txt', 'package.json', 'go.mod')
                                THEN 6
                           WHEN {entryContent}
                                 OR {entryName} THEN 7
                       END AS overview_rank,
                       CASE WHEN {entryContent} THEN 0 ELSE 1 END AS entry_order
                FROM code_chunks c
                JOIN repos r ON r.id = c.repo_id
                WHERE c.repo_id = ? AND r.user_id = ?
                  AND (c.chunk_type IN ('DOC', 'TYPE', 'CONFIG')
                       OR (c.chunk_type IN ('METHOD', 'LINES')
                           AND c.language IN ('python', 'javascript', 'typescript', 'go')))
            ) AS x
            WHERE x.overview_rank IS NOT NULL
            ORDER BY x.overview_rank = 5, x.overview_rank, x.entry_order,
                     length(x.file_path) - length(replace(x.file_path, '/', '')),
                     x.file_path, x.start_line
            LIMIT ?
            """.replace("{entryContent}", ENTRY_CONTENT).replace("{entryName}", ENTRY_NAME);

    static final int OVERVIEW_FETCH_LIMIT = 400;

    private static final RowMapper<RankedRow> OVERVIEW_MAPPER = (rs, rowNum) -> new RankedRow(
            mapChunk(rs), rs.getInt("overview_rank"));

    record RankedRow(RetrievedChunk chunk, int rank) {
    }

    /** Map first, then at most two thirds of final-top-k overview excerpts in total, so fused hits still fit. */
    List<ScoredChunk> overviewPieces(Long userId, Long repoId) {
        int slots = Math.max(1, (int) Math.ceil(props.finalTopKFor(true) * 2.0 / 3.0));
        List<ScoredChunk> out = new ArrayList<>();
        if (repoMap != null) {
            repoMap.build(userId, repoId).ifPresent(out::add);
        }
        List<RankedRow> rows = new ArrayList<>();
        List<RankedRow> fetched = jdbc.query(OVERVIEW_SQL, OVERVIEW_MAPPER, repoId, userId, OVERVIEW_FETCH_LIMIT);
        if (fetched != null) {
            rows.addAll(fetched);
        }
        scriptEntry(userId, repoId, rows).ifPresent(c -> rows.add(0, new RankedRow(c, 7)));
        for (RetrievedChunk c : pickOverview(rows, slots - out.size())) {
            out.add(new ScoredChunk(c, 0.0, null, null));
        }
        return out.size() > slots ? out.subList(0, slots) : out;
    }

    static final int MAX_CALLERS = 2;
    static final int MAX_CALLEES = 2;
    private static final int MAX_CALL_NAMES = 20;

    /** Functions and methods of one file by exact name, in the order the names are given. */
    static final String CALLEE_SQL = """
            SELECT c.id, c.file_path, c.symbol_name, c.chunk_type, c.start_line, c.end_line, c.content, c.commit_sha
            FROM code_chunks c
            JOIN repos r ON r.id = c.repo_id
            WHERE c.repo_id = ? AND r.user_id = ?
              AND c.chunk_type = 'METHOD'
              AND c.file_path = ?
              AND c.symbol_name = ANY(?::text[])
            ORDER BY array_position(?::text[], c.symbol_name), c.start_line
            """;

    /** {@code name(} not reached through another object, and {@code self.name(}, {@code this.name(}. */
    private static final Pattern PLAIN_CALL = Pattern.compile("(?<![\\w$.#])([A-Za-z_$][\\w$]*)\\s*\\(");
    private static final Pattern OWN_CALL = Pattern.compile("\\b(?:self|this|cls)\\.([A-Za-z_$][\\w$]*)\\s*\\(");
    private static final Pattern RETURNED_CALL = Pattern.compile(
            "\\breturn\\s+(?:await\\s+)?((?:self|this|cls)\\.)?([A-Za-z_$][\\w$]*)\\s*\\(");
    private static final Set<String> NOT_CALLS = Set.of(
            "if", "for", "while", "switch", "catch", "return", "function", "new", "super", "typeof", "sizeof",
            "elif", "with", "assert", "print", "len", "isinstance", "range", "make", "append", "require", "import");

    /**
     * A selected function's helper in the same file answers the rest of "how does it work?": {@code get()} in
     * requests only returns {@code request(...)}. The first {@link #MAX_CALLERS} METHOD excerpts bring at most
     * {@link #MAX_CALLEES} callees, each placed after its caller; when the list is full, a callee takes the place of
     * the lowest-ranked excerpt that is not pinned. One query per caller, nothing when no name is called.
     */
    List<ScoredChunk> withCallees(List<ScoredChunk> selected, Set<Long> pinned, int limit, Long userId, Long repoId) {
        List<ScoredChunk> out = new ArrayList<>(selected);
        Set<String> present = new HashSet<>();
        for (ScoredChunk s : selected) {
            present.add(s.chunk().filePath() + "#" + s.chunk().symbolName());
        }
        List<RetrievedChunk> callers = selected.stream().map(ScoredChunk::chunk)
                .filter(c -> "METHOD".equals(c.chunkType()) && c.symbolName() != null)
                .limit(MAX_CALLERS).toList();
        int added = 0;
        for (RetrievedChunk caller : callers) {
            List<String> names = calleeNames(caller);
            if (names.isEmpty() || added == MAX_CALLEES) {
                continue;
            }
            List<RetrievedChunk> found = jdbc.query(CALLEE_SQL, ps -> {
                ps.setLong(1, repoId);
                ps.setLong(2, userId);
                ps.setString(3, caller.filePath());
                ps.setArray(4, ps.getConnection().createArrayOf("text", names.toArray()));
                ps.setArray(5, ps.getConnection().createArrayOf("text", names.toArray()));
            }, (rs, n) -> mapChunk(rs));
            int placed = 0;
            for (RetrievedChunk callee : found == null ? List.<RetrievedChunk>of() : found) {
                if (added == MAX_CALLEES) {
                    break;
                }
                if (!present.add(callee.filePath() + "#" + callee.symbolName())) {
                    continue;
                }
                if (out.size() >= limit && !dropLowestUnpinned(out, pinned, selected, callers)) {
                    return out;
                }
                // after the caller, in the order the names were asked for: the returned call first
                int at = indexOf(out, caller) + 1 + placed;
                out.add(at, new ScoredChunk(callee, 0.0, null, null));
                placed++;
                added++;
            }
        }
        return out;
    }

    /** Names a function calls that could be functions of its own file: {@code name} and {@code Type.name}. */
    static List<String> calleeNames(RetrievedChunk caller) {
        String symbol = caller.symbolName();
        int dot = symbol.lastIndexOf('.');
        String own = symbol.substring(dot + 1);
        String type = dot < 0 ? null : symbol.substring(0, dot);
        String body = caller.content() == null ? "" : caller.content();
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        // A function that returns another's result hands its work over to it, so those calls come first:
        // res.send calls this.get and this.type before it returns this.json(chunk)
        Matcher returned = RETURNED_CALL.matcher(body);
        while (returned.find() && names.size() < MAX_CALL_NAMES) {
            String name = returned.group(2);
            if (name.equals(own) || NOT_CALLS.contains(name) || (returned.group(1) != null && type == null)) {
                continue;
            }
            if (returned.group(1) == null) {
                names.add(name);
            }
            if (type != null) {
                names.add(type + "." + name);
            }
        }
        Matcher m = PLAIN_CALL.matcher(body);
        while (m.find() && names.size() < MAX_CALL_NAMES) {
            String name = m.group(1);
            if (!name.equals(own) && !NOT_CALLS.contains(name)) {
                names.add(name);
                if (type != null) {
                    names.add(type + "." + name);
                }
            }
        }
        m = OWN_CALL.matcher(body);
        while (type != null && m.find() && names.size() < MAX_CALL_NAMES) {
            if (!m.group(1).equals(own)) {
                names.add(type + "." + m.group(1));
            }
        }
        return List.copyOf(names);
    }

    /** Drops the last excerpt that is neither pinned, nor a caller, nor a callee just added. */
    private static boolean dropLowestUnpinned(List<ScoredChunk> out, Set<Long> pinned, List<ScoredChunk> selected,
                                              List<RetrievedChunk> callers) {
        for (int i = out.size() - 1; i >= 0; i--) {
            ScoredChunk s = out.get(i);
            if (!pinned.contains(s.chunk().id()) && selected.contains(s) && !callers.contains(s.chunk())) {
                out.remove(i);
                return true;
            }
        }
        return false;
    }

    private static int indexOf(List<ScoredChunk> out, RetrievedChunk chunk) {
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i).chunk() == chunk) {
                return i;
            }
        }
        return out.size() - 1;
    }

    /** The first chunk of a Python file, preferring the named function. Same repository and owner filters. */
    static final String SCRIPT_ENTRY_SQL = """
            SELECT c.id, c.file_path, c.symbol_name, c.chunk_type, c.start_line, c.end_line, c.content, c.commit_sha
            FROM code_chunks c
            JOIN repos r ON r.id = c.repo_id
            WHERE c.repo_id = ? AND r.user_id = ?
              AND c.language = 'python'
              AND (right('/' || c.file_path, char_length(?)) = ? OR right('/' || c.file_path, char_length(?)) = ?)
            ORDER BY (c.symbol_name = ?) DESC, length(c.file_path), c.start_line
            LIMIT 1
            """;

    /**
     * The function a {@code pyproject.toml} installs as a command is the program's entry point, whatever else looks
     * like one. Read from the project file already fetched; one query, only when a scripts table names a target.
     */
    private java.util.Optional<RetrievedChunk> scriptEntry(Long userId, Long repoId, List<RankedRow> rows) {
        for (RankedRow r : rows) {
            String path = r.chunk().filePath();
            if (r.rank() == 6 && path != null && path.toLowerCase(Locale.ROOT).matches("(?:.*/)?pyproject[.]toml")) {
                String target = scriptTarget(r.chunk().content());
                if (target == null) {
                    return java.util.Optional.empty();
                }
                String module = target.substring(0, target.indexOf(':')).replace('.', '/');
                String function = target.substring(target.indexOf(':') + 1);
                String file = "/" + module + ".py";
                String init = "/" + module + "/__init__.py";
                List<RetrievedChunk> found = jdbc.query(SCRIPT_ENTRY_SQL, (rs, n) -> mapChunk(rs), repoId, userId,
                        file, file, init, init, function);
                return found == null || found.isEmpty() ? java.util.Optional.empty()
                        : java.util.Optional.of(found.get(0));
            }
        }
        return java.util.Optional.empty();
    }

    private static final Pattern TOML_TABLE = Pattern.compile("^\\s*\\[([^\\]]+)]\\s*(?:#.*)?$");
    private static final Pattern SCRIPT_LINE = Pattern.compile(
            "^\\s*[\\w.-]+\\s*=\\s*[\"']([A-Za-z_][\\w.]*:[A-Za-z_]\\w*)[\"']\\s*(?:#.*)?$");

    /**
     * The first {@code module:function} of a {@code [project.scripts]} or {@code [tool.poetry.scripts]} table, or
     * null. A tolerant line reader rather than a TOML parser: only these two tables and quoted string values count.
     */
    static String scriptTarget(String pyproject) {
        if (pyproject == null) {
            return null;
        }
        boolean inScripts = false;
        for (String line : pyproject.split("\\R")) {
            Matcher table = TOML_TABLE.matcher(line);
            if (table.matches()) {
                String name = table.group(1).strip();
                inScripts = name.equals("project.scripts") || name.equals("tool.poetry.scripts");
                continue;
            }
            Matcher script = inScripts ? SCRIPT_LINE.matcher(line) : null;
            if (script != null && script.matches()) {
                return script.group(1);
            }
        }
        return null;
    }

    /**
     * Pure choice of overview excerpts from the ranked rows: the first README section, the application class, the
     * first window of the top-level build file, the first window of the application config, then one type per
     * package by priority (controller, service, config, other), then the second README section. Without a Spring
     * application or a Maven/Gradle file, the first entry point and project file of another language take those
     * places.
     */
    static List<RetrievedChunk> pickOverview(List<RankedRow> rows, int slots) {
        if (slots <= 0) {
            return List.of();
        }
        List<RetrievedChunk> readme = new ArrayList<>();
        RetrievedChunk app = null;
        RetrievedChunk build = null;
        RetrievedChunk config = null;
        RetrievedChunk project = null;
        RetrievedChunk entry = null;
        String readmeFile = null;
        java.util.Map<String, RetrievedChunk> typePerPackage = new java.util.LinkedHashMap<>();
        for (RankedRow r : rows) {
            RetrievedChunk c = r.chunk();
            switch (r.rank()) {
                case 1 -> {
                    if (readmeFile == null) {
                        readmeFile = c.filePath();
                    }
                    if (c.filePath().equals(readmeFile) && readme.size() < 2) {
                        readme.add(c);
                    }
                }
                case 2 -> app = app == null ? c : app;
                case 3 -> build = build == null ? c : build;
                case 4 -> config = config == null ? c : config;
                case 5 -> {
                    if (!isStructure(c.filePath())) {
                        continue;
                    }
                    String pkg = RepoMapBuilder.packageOf(c.filePath());
                    RetrievedChunk current = typePerPackage.get(pkg);
                    if (current == null || typePriority(c) < typePriority(current)) {
                        typePerPackage.put(pkg, c);
                    }
                }
                case 6 -> project = project == null ? c : project;
                case 7 -> entry = entry == null ? c : entry;
                default -> {
                }
            }
        }
        // A Java build file and Spring application keep their places; the other languages fill only empty ones.
        app = app == null ? entry : app;
        build = build == null ? project : build;
        List<RetrievedChunk> types = new ArrayList<>(typePerPackage.values());
        types.sort(Comparator.comparingInt(HybridRetriever::typePriority));

        List<RetrievedChunk> ordered = new ArrayList<>();
        if (!readme.isEmpty()) {
            ordered.add(readme.get(0));
        }
        if (app != null) {
            ordered.add(app);
        }
        if (build != null) {
            ordered.add(build);
        }
        if (config != null) {
            ordered.add(config);
        }
        for (RetrievedChunk t : types) {
            if (app == null || t.id() != app.id()) {
                ordered.add(t);
            }
        }
        if (readme.size() > 1) {
            ordered.add(readme.get(1));
        }
        return ordered.size() > slots ? ordered.subList(0, slots) : ordered;
    }

    private static final Pattern NOT_STRUCTURE = Pattern.compile("(?:^|.*/)(?:docs?|examples?|samples?|tests?)/.*");

    /**
     * A type that shows the structure of the code: documentation helpers, examples, tests and housekeeping files say
     * nothing about it, so they never fill the overview's one-type-per-package places.
     */
    static boolean isStructure(String path) {
        return path != null && !ExcerptSelection.isHousekeeping(path)
                && !NOT_STRUCTURE.matcher(path.toLowerCase(Locale.ROOT)).matches();
    }

    /** Controllers first, then services, then configuration, then other types (from the TYPE overview annotations). */
    static int typePriority(RetrievedChunk typeChunk) {
        String c = typeChunk.content() == null ? "" : typeChunk.content();
        if (c.contains("@RestController") || c.contains("@Controller")) {
            return 0;
        }
        if (c.contains("@Service")) {
            return 1;
        }
        if (c.contains("@Configuration")) {
            return 2;
        }
        return 3;
    }

    // single-signal paths (production SQL; used by retrieve and by the benchmark)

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
    private List<Scored> vectorCandidates(Long userId, Long repoId, float[] questionVector) {

        String vector = VectorLiteral.of(questionVector);

        List<Scored> vectorHits = new ArrayList<>(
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
        vectorHits.sort(Comparator.comparingDouble(Scored::score));
        return vectorHits;
    }

    /** Keyword candidates in ts_rank_cd order; empty when the question has no usable terms. */
    private List<Scored> keywordCandidates(Long userId, Long repoId, String question) {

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
        List<Scored> hits = keywordCandidates(userId, repoId, question);
        List<ScoredChunk> out = new ArrayList<>(hits.size());
        for (int i = 0; i < hits.size(); i++) {
            out.add(new ScoredChunk(hits.get(i).chunk(), 0.0, null, (double) (i + 1)));
        }
        return out;
    }

    // repository-scoped evidence for the not-found gate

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

    private List<IdentifierMatch> queryIdentifiers(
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

}
