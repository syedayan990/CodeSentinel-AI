package io.github.syedayan990.codesentinel.rag;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * When a LIST, LOOKUP or GENERAL question names a file ({@code compose.yaml}, {@code pom.xml},
 * {@code application.yml} ...), that file is sent whole: its chunks in line order, merged into one excerpt, ahead of
 * the other excerpts. It may use the prompt budget except what at least {@link #MIN_OTHERS} other excerpts need, and
 * it takes priority over the per-file cap for that file only. When it still does not fit, the excerpt says which line
 * range is missing ({@code missing_lines}), and the prompt asks the model to name that range in its gap line.
 *
 * <p>Same repository and owner filter as every retrieval query. Only verbatim chunks are merged (never the synthetic
 * TYPE overview), by their line numbers, so overlapping windows are not repeated.
 */
final class NamedFileExcerpt {

    /** Other excerpts that always keep their place next to a named file. */
    static final int MIN_OTHERS = 4;

    /** Chunk type of a merged whole file; {@code FILE:<from>-<to>} when lines from..to are missing. */
    static final String TYPE = "FILE";

    static final int FETCH_LIMIT = 400;

    /** Rough size of one excerpt's header, closing tag and separators (characters). */
    private static final int EXCERPT_OVERHEAD = 160;

    /** A file name a question can name: name.ext with a known extension, or a well-known extension-less file. */
    private static final Pattern FILE_NAME = Pattern.compile(
            "(?<![\\w./-])((?:[\\w-]+[.])+(?:ya?ml|xml|properties|json|toml|gradle|kts|conf|cfg|ini|env|sql|md|txt"
                    + "|java|kt|js|jsx|mjs|cjs|ts|tsx|py|go|rb|sh|tf)"
                    + "|go[.]mod|Dockerfile|Makefile|Jenkinsfile|Procfile)(?![\\w-])",
            Pattern.CASE_INSENSITIVE);

    static final String SQL = """
            SELECT c.id, c.file_path, c.symbol_name, c.chunk_type, c.start_line, c.end_line, c.content, c.commit_sha
            FROM code_chunks c
            JOIN repos r ON r.id = c.repo_id
            WHERE c.repo_id = ? AND r.user_id = ?
              AND (lower(c.file_path) = ? OR lower(c.file_path) LIKE ? ESCAPE '\\')
              AND c.chunk_type <> 'TYPE'
            ORDER BY c.file_path, c.start_line
            LIMIT ?
            """;

    private static final RowMapper<RetrievedChunk> MAPPER = (rs, n) -> new RetrievedChunk(rs.getLong("id"),
            rs.getString("file_path"), rs.getString("symbol_name"), rs.getString("chunk_type"),
            rs.getInt("start_line"), rs.getInt("end_line"), rs.getString("content"), rs.getString("commit_sha"));

    private NamedFileExcerpt() {
    }

    /** Whether the question type gets the whole named file (an overview has its own selection). */
    static boolean appliesTo(QuestionIntent.Type type) {
        return type == QuestionIntent.Type.LIST || type == QuestionIntent.Type.LOOKUP
                || type == QuestionIntent.Type.GENERAL;
    }

    /** The first file name the question names, lower case. */
    static Optional<String> nameIn(String question) {
        if (question == null) {
            return Optional.empty();
        }
        Matcher m = FILE_NAME.matcher(question);
        return m.find() ? Optional.of(m.group(1).toLowerCase(Locale.ROOT)) : Optional.empty();
    }

    /** The missing line range of a merged file excerpt ({@code "181-300"}), or null when it is complete. */
    static String missingLines(RetrievedChunk chunk) {
        String type = chunk == null ? null : chunk.chunkType();
        return type != null && type.startsWith(TYPE + ":") ? type.substring(TYPE.length() + 1) : null;
    }

    /**
     * {@code selected} with the named file merged and put first (its other chunks removed), or {@code selected}
     * unchanged when the question names no indexed file or nothing fits.
     */
    static List<ScoredChunk> complete(JdbcTemplate jdbc, Long userId, Long repoId, String question,
                                      List<ScoredChunk> selected, int maxContextChars, int finalTopK) {
        Optional<String> name = nameIn(question);
        if (name.isEmpty()) {
            return selected;
        }
        String file = name.get();
        String like = "%/" + file.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        List<RetrievedChunk> rows = jdbc.query(SQL, MAPPER, repoId, userId, file, like, FETCH_LIMIT);
        if (rows == null || rows.isEmpty()) {
            return selected;
        }
        String path = choosePath(rows, selected);
        List<RetrievedChunk> chunks = rows.stream().filter(c -> c.filePath().equals(path))
                .sorted(Comparator.comparingInt(RetrievedChunk::startLine)).toList();

        List<ScoredChunk> others = new ArrayList<>();
        for (ScoredChunk s : selected) {
            if (!path.equals(s.chunk().filePath()) && others.size() < Math.max(0, finalTopK - 1)) {
                others.add(s);
            }
        }
        int reserve = 0;
        for (int i = 0; i < Math.min(MIN_OTHERS, others.size()); i++) {
            String content = others.get(i).chunk().content();
            reserve += escapedLength(content == null ? "" : content) + EXCERPT_OVERHEAD;
        }
        int budget = maxContextChars - reserve - EXCERPT_OVERHEAD;
        if (budget < 200) {
            return selected;
        }

        // merge by line number: an overlapping window does not repeat its lines
        StringBuilder text = new StringBuilder();
        int used = 0;                                     // escaped length of text, kept as it grows
        int first = chunks.get(0).startLine();
        int shownEnd = first - 1;
        int lastLine = first - 1;
        boolean full = true;
        for (RetrievedChunk c : chunks) {
            lastLine = Math.max(lastLine, c.endLine());
            if (!full) {
                continue;
            }
            String[] lines = (c.content() == null ? "" : c.content()).split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                int lineNo = c.startLine() + i;
                if (lineNo <= shownEnd) {
                    continue;
                }
                String piece = (text.isEmpty() ? "" : "\n") + lines[i];
                int size = escapedLength(piece);
                if (used + size > budget) {
                    full = false;
                    break;
                }
                text.append(piece);
                used += size;
                shownEnd = lineNo;
            }
        }
        if (shownEnd < first) {
            return selected;
        }
        String type = shownEnd < lastLine ? TYPE + ":" + (shownEnd + 1) + "-" + lastLine : TYPE;
        RetrievedChunk head = chunks.get(0);
        RetrievedChunk merged = new RetrievedChunk(head.id(), path, null, type, first, shownEnd, text.toString(),
                head.commitSha());

        List<ScoredChunk> out = new ArrayList<>(others.size() + 1);
        out.add(new ScoredChunk(merged, 0.0, null, null));
        out.addAll(others);
        return out;
    }

    /** The retrieved file if one was retrieved; otherwise the only, else the shallowest, match. */
    private static String choosePath(List<RetrievedChunk> rows, List<ScoredChunk> selected) {
        Map<String, Integer> paths = new LinkedHashMap<>();
        for (RetrievedChunk r : rows) {
            paths.merge(r.filePath(), 1, Integer::sum);
        }
        for (ScoredChunk s : selected) {
            if (paths.containsKey(s.chunk().filePath())) {
                return s.chunk().filePath();
            }
        }
        return paths.keySet().stream()
                .min(Comparator.comparingInt((String p) -> p.length() - p.replace("/", "").length())
                        .thenComparing(Comparator.naturalOrder()))
                .orElseThrow();
    }

    /** Length after PromptBuilder's XML escaping (&amp; &lt; &gt; &quot; &apos;). */
    static int escapedLength(CharSequence s) {
        int n = s.length();
        for (int i = 0; i < s.length(); i++) {
            switch (s.charAt(i)) {
                case '&' -> n += 4;
                case '<', '>' -> n += 3;
                case '"', '\'' -> n += 5;
                default -> {
                }
            }
        }
        return n;
    }
}
