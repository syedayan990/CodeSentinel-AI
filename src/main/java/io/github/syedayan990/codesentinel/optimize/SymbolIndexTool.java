package io.github.syedayan990.codesentinel.optimize;

import io.github.syedayan990.codesentinel.guard.OutputGuard;
import io.github.syedayan990.codesentinel.rag.QuestionIntent;
import io.github.syedayan990.codesentinel.rag.api.Citation;
import io.github.syedayan990.codesentinel.repos.Repo;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Answers pure "where is X?" questions directly from the
 * repository symbol index.
 * <p>
 * No embedding or model call is required for a successful lookup.
 * <p>
 * Security:
 * - Every lookup is restricted to the selected repository.
 * - Repository ownership is enforced through repos.user_id.
 * - Ambiguous and potentially truncated results fall back to RAG.
 * - Repository-controlled file paths are rendered safely.
 */
@Component
public class SymbolIndexTool {

    /**
     * More than this many distinct declarations is too ambiguous
     * for a direct symbol-index answer.
     */
    static final int MAX_SYMBOLS = 5;

    /**
     * Maximum database rows fetched by either lookup.
     * <p>
     * A result reaching this limit may have been truncated.
     * Such results must fall back to normal RAG.
     */
    static final int QUERY_LIMIT = MAX_SYMBOLS * 4;

    /**
     * Maximum question length accepted by the deterministic
     * location-question parser.
     */
    static final int MAX_QUESTION_CHARS = 160;

    private static final Set<String> TYPE_KINDS =
            Set.of("CLASS", "INTERFACE", "ENUM", "RECORD", "STRUCT", "TYPE", "NAMESPACE");

    /**
     * A symbol from a pure location question.
     * <p>
     * Examples:
     * UserService
     * Outer.Inner
     * OwnerController.processFindForm
     * <p>
     * A plain word ("user", "load") may just be English, so it is answered only when it names a type; a function
     * of that name is left to normal RAG.
     */
    public record SymbolTarget(String name, String owner, boolean plainWord) {

        public SymbolTarget(String name, String owner) {
            this(name, owner, false);
        }
    }

    public record Answer(String text, List<Citation> citations) {
    }

    record Row(
            String name,
            String kind,
            String parent,
            String filePath,
            int line,
            Integer typeEnd
    ) {
    }

    /**
     * Exact symbol lookup.
     * <p>
     * Supports:
     * - Exact symbol name.
     * - Nested symbol name.
     * - Simple nested type name.
     * - Member name scoped to its owner.
     * <p>
     * Parameters:
     * full, full, full, owner, name, owner, owner, owner,
     * repoId, userId, limit.
     */
    static final String LOOKUP = """
            SELECT s.name, s.kind, s.parent_name, s.file_path, s.line_number,
                   (
                       SELECT max(c.end_line)
                       FROM code_chunks c
                       WHERE c.repo_id = s.repo_id
                         AND c.file_path = s.file_path
                         AND s.kind IN ('CLASS', 'INTERFACE', 'ENUM', 'RECORD', 'ANNOTATION',
                                        'STRUCT', 'TYPE', 'NAMESPACE')
                         AND (
                               (c.chunk_type = 'TYPE'
                                AND c.symbol_name = s.name
                                AND c.start_line <= s.line_number
                                AND c.end_line >= s.line_number)
                            OR left(c.symbol_name, char_length(s.name) + 1) = s.name || '.'
                            OR (c.chunk_type = 'LINES' AND c.symbol_name = s.name)
                         )
                   ) AS type_end
            FROM symbols s
            JOIN repos r ON r.id = s.repo_id
            WHERE (
                    s.name = ?
                    OR right(s.name, char_length(?) + 1) = '.' || ?
                    OR (
                        CAST(? AS text) IS NOT NULL
                        AND s.name = ?
                        AND (
                            s.parent_name = ?
                            OR right(
                                s.parent_name,
                                char_length(?) + 1
                            ) = '.' || ?
                        )
                    )
                  )
              AND s.repo_id = ?
              AND r.user_id = ?
            ORDER BY
                s.kind IN ('CLASS', 'INTERFACE', 'ENUM', 'RECORD', 'STRUCT', 'TYPE', 'NAMESPACE') DESC,
                s.file_path,
                s.line_number
            LIMIT ?
            """;

    /**
     * Case-insensitive fallback for an unqualified symbol name.
     * <p>
     * Uses idx_symbols_repo_lower_name.
     * <p>
     * Parameters:
     * repoId, name, userId, limit.
     */
    static final String LOOKUP_IGNORE_CASE = """
            SELECT s.name, s.kind, s.parent_name, s.file_path, s.line_number,
                   (
                       SELECT max(c.end_line)
                       FROM code_chunks c
                       WHERE c.repo_id = s.repo_id
                         AND c.file_path = s.file_path
                         AND s.kind IN ('CLASS', 'INTERFACE', 'ENUM', 'RECORD', 'ANNOTATION',
                                        'STRUCT', 'TYPE', 'NAMESPACE')
                         AND (
                               (c.chunk_type = 'TYPE'
                                AND c.symbol_name = s.name
                                AND c.start_line <= s.line_number
                                AND c.end_line >= s.line_number)
                            OR left(c.symbol_name, char_length(s.name) + 1) = s.name || '.'
                            OR (c.chunk_type = 'LINES' AND c.symbol_name = s.name)
                         )
                   ) AS type_end
            FROM symbols s
            JOIN repos r ON r.id = s.repo_id
            WHERE s.repo_id = ?
              AND lower(s.name) = lower(?)
              AND r.user_id = ?
            ORDER BY
                s.kind IN ('CLASS', 'INTERFACE', 'ENUM', 'RECORD', 'STRUCT', 'TYPE', 'NAMESPACE') DESC,
                s.file_path,
                s.line_number
            LIMIT ?
            """;

    private static final String IDENT =
            "`?([A-Za-z_$][\\w$]*(?:[.#][A-Za-z_$][\\w$]*){0,3})(?:\\(\\))?`?";

    private static final String KIND =
            "(?:class|interface|enum|record|method|function|type|file)";

    private static final Pattern PLAIN_WORD = Pattern.compile("[a-z]+");

    /**
     * Backticks, a call's "()" or a kind word ("the load function") show the asker means code, not an English word.
     * "file" is left out: "which file has user?" says nothing about what user is.
     */
    private static final Pattern CODE_CUE =
            Pattern.compile("`|\\(\\)|\\b(?:class|interface|enum|record|method|function|type)\\b");

    private static final List<Pattern> LOCATION_QUESTIONS = List.of(

            // Where is X?
            // Where's X class?
            // Where can I find X?
            Pattern.compile(
                    "^(?:where\\s+is|where's|where\\s+can\\s+i\\s+find"
                            + "|where\\s+do\\s+i\\s+find|find|locate|location\\s+of)"
                            + "\\s+(?:the\\s+)?(?:"
                            + KIND + "\\s+)?"
                            + IDENT
                            + "(?:\\s+" + KIND + ")?"
                            + "(?:\\s+(?:defined|declared|located|implemented|written))?$"
            ),

            // Which file contains X?
            // What file defines X?
            Pattern.compile(
                    "^(?:which|what)\\s+file\\s+(?:has|contains|defines|declares|holds)"
                            + "\\s+(?:the\\s+)?(?:"
                            + KIND + "\\s+)?"
                            + IDENT
                            + "(?:\\s+" + KIND + ")?$"
            ),

            // X kahan hai?
            // X class kahan defined hai?
            // X kidhar hai?
            Pattern.compile(
                    "^(?:" + KIND + "\\s+)?"
                            + IDENT
                            + "(?:\\s+" + KIND + ")?"
                            + "\\s+(?:kahan|kahaan|kaha|kidhar)"
                            + "(?:\\s+(?:defined|define|declared|likha|likhi))?"
                            + "\\s+(?:hai|he|h|hain)$"
            ),

            // X kis file me hai?
            Pattern.compile(
                    "^(?:" + KIND + "\\s+)?"
                            + IDENT
                            + "(?:\\s+" + KIND + ")?"
                            + "\\s+kis\\s+file\\s+(?:me|mein|mai)"
                            + "(?:\\s+(?:defined|define|likha))?"
                            + "\\s+(?:hai|he|h)$"
            )
    );

    private static final Pattern SPACES =
            Pattern.compile("\\s+");

    private static final Pattern EDGE =
            Pattern.compile("^[\\s\"']+|[\\s\"'?.!]+$");

    private static final Set<String> NOT_IDENTIFIERS = Set.of(
        "it", "this", "that", "the", "a", "an", "file", "class", "method",
        "function", "code", "main", "everything", "anything", "something"
    );

    private final JdbcTemplate jdbc;

    public SymbolIndexTool(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Identifies a pure location question.
     * <p>
     * Examples:
     * "Where is UserService?"
     * "Which file contains UserService?"
     * "OwnerController.processFindForm kahan hai?"
     * <p>
     * Questions asking for explanation or behaviour do not
     * qualify and should continue through normal RAG.
     */
    public static Optional<SymbolTarget> target(String question) {

        if (question == null
                || question.isBlank()
                || question.length() > MAX_QUESTION_CHARS) {
            return Optional.empty();
        }

        // An overview question ("explain this repo", "project kya karta hai") is never a
        // symbol look-up; it needs the repository map and the model.
        if (QuestionIntent.isOverview(question)) {
            return Optional.empty();
        }

        String normalized = Normalizer.normalize(
                question,
                Normalizer.Form.NFKC
        ).strip();

        String q = SPACES.matcher(normalized)
                .replaceAll(" ");

        q = EDGE.matcher(q).replaceAll("");

        String lower = q.toLowerCase(Locale.ROOT);

        for (Pattern pattern : LOCATION_QUESTIONS) {

            Matcher matcher = pattern.matcher(lower);

            if (matcher.matches()) {

                // Preserve the original case of the Java identifier.
                String identifier = q.substring(
                        matcher.start(1),
                        matcher.end(1)
                );

                if (NOT_IDENTIFIERS.contains(identifier.toLowerCase(Locale.ROOT))) {
                    return Optional.empty();
                }

                SymbolTarget target = parseIdentifier(identifier);
                boolean plainWord = PLAIN_WORD.matcher(identifier).matches() && !CODE_CUE.matcher(lower).find();
                return Optional.of(new SymbolTarget(target.name(), target.owner(), plainWord));
            }
        }

        return Optional.empty();
    }

    /**
     * Converts an identifier into its symbol name and optional owner.
     * <p>
     * Examples:
     * UserService
     * -> name=UserService, owner=null
     * <p>
     * Outer.Inner
     * -> name=Inner, owner=Outer
     * <p>
     * OwnerController.processFindForm
     * -> name=processFindForm, owner=OwnerController
     */
    private static SymbolTarget parseIdentifier(String identifier) {

        String normalized = identifier.replace('#', '.');

        int dot = normalized.lastIndexOf('.');

        if (dot < 0) {
            return new SymbolTarget(normalized, null);
        }

        return new SymbolTarget(
                normalized.substring(dot + 1),
                normalized.substring(0, dot)
        );
    }

    /**
     * Answers a symbol lookup using the indexed repository symbols.
     * <p>
     * Returns empty when:
     * - Repository is missing or not indexed.
     * - Target is missing.
     * - The lookup reaches its row limit.
     * - No symbol matches.
     * - Too many distinct symbols match.
     */
    public Optional<Answer> answer(
            long userId,
            Repo repo,
            SymbolTarget target
    ) {

        if (repo == null
                || repo.getId() == null
                || repo.getLastIndexedSha() == null
                || target == null
                || target.name() == null
                || target.name().isBlank()) {

            return Optional.empty();
        }

        String owner = target.owner();

        String full = owner == null
                ? target.name()
                : owner + "." + target.name();

        List<Row> rows = jdbc.query(
                LOOKUP,
                (rs, rowNumber) -> row(rs),
                full,
                full,
                full,
                owner,
                target.name(),
                owner,
                owner,
                owner,
                repo.getId(),
                userId,
                QUERY_LIMIT
        );

        /*
         * Reaching the limit means the result could be truncated.
         * Never generate a direct answer using potentially
         * incomplete symbol results.
         */
        if (rows.size() >= QUERY_LIMIT) {
            return Optional.empty();
        }

        /*
         * Case-insensitive lookup is used only when the initial
         * lookup returned no rows and no owner was specified.
         */
        if (rows.isEmpty() && owner == null) {

            rows = jdbc.query(
                    LOOKUP_IGNORE_CASE,
                    (rs, rowNumber) -> row(rs),
                    repo.getId(),
                    target.name(),
                    userId,
                    QUERY_LIMIT
            );

            if (rows.size() >= QUERY_LIMIT) {
                return Optional.empty();
            }
        }

        List<Row> symbols = mergeOverloads(rows);

        if (symbols.isEmpty() || symbols.size() > MAX_SYMBOLS) {
            return Optional.empty();
        }

        if (target.plainWord() && !symbols.stream().allMatch(s -> isTypeKind(s.kind()))) {
            return Optional.empty();
        }

        List<Citation> citations = new ArrayList<>();

        for (int i = 0; i < symbols.size(); i++) {

            Row symbol = symbols.get(i);

            int endLine = symbol.typeEnd() == null
                    ? symbol.line()
                    : Math.max(symbol.line(), symbol.typeEnd());

            String symbolReference =
                    symbol.parent() == null || isTypeKind(symbol.kind())
                            ? symbol.name()
                            : symbol.parent() + "." + symbol.name();

            citations.add(
                    Citation.of(
                            i + 1,
                            repo.getFullName(),
                            repo.getLastIndexedSha(),
                            symbol.filePath(),
                            symbol.line(),
                            endLine,
                            symbolReference
                    )
            );
        }

        String answerText = text(symbols);

        // Fail closed: text the output guard would change falls back to normal RAG.
        if (OutputGuard.needsSanitizing(answerText)) {
            return Optional.empty();
        }

        return Optional.of(
                new Answer(answerText, citations)
        );
    }

    private static Row row(ResultSet rs) throws SQLException {

        return new Row(
                rs.getString("name"),
                rs.getString("kind"),
                rs.getString("parent_name"),
                rs.getString("file_path"),
                rs.getInt("line_number"),
                (Integer) rs.getObject("type_end")
        );
    }

    private static boolean isTypeKind(String kind) {
        return kind != null && TYPE_KINDS.contains(kind);
    }

    /**
     * Overloads of the same method in the same type count once.
     * <p>
     * Constructors are removed when their corresponding type
     * is already present in the lookup results.
     */
    static List<Row> mergeOverloads(List<Row> rows) {

        Set<String> types = new HashSet<>();

        for (Row row : rows) {

            if (isTypeKind(row.kind())) {

                types.add(row.name());

                int dot = row.name().lastIndexOf('.');

                String simpleName = dot < 0
                        ? row.name()
                        : row.name().substring(dot + 1);

                types.add(simpleName);
            }
        }

        Map<OverloadKey, Row> unique = new LinkedHashMap<>();

        for (Row row : rows) {

            if ("CONSTRUCTOR".equals(row.kind())
                    && types.contains(row.name())) {
                continue;
            }

            OverloadKey key = new OverloadKey(
                    row.kind(),
                    row.parent(),
                    row.name(),
                    row.filePath()
            );

            unique.putIfAbsent(key, row);
        }

        return new ArrayList<>(unique.values());
    }

    private record OverloadKey(
            String kind,
            String parent,
            String name,
            String filePath
    ) {
    }

    /**
     * Creates a readable answer from indexed symbol declarations.
     * <p>
     * No model generation is involved.
     */
    static String text(List<Row> symbols) {

        if (symbols.size() == 1) {
            return describe(symbols.get(0)) + " [1].";
        }

        StringBuilder sb = new StringBuilder()
                .append(codeSpan(symbols.get(0).name()))
                .append(" is declared in ")
                .append(symbols.size())
                .append(" places:\n");

        for (int i = 0; i < symbols.size(); i++) {

            sb.append("- ")
                    .append(describe(symbols.get(i)))
                    .append(" [")
                    .append(i + 1)
                    .append("]\n");
        }

        return sb.toString().strip();
    }

    private static String describe(Row row) {

        String kind = row.kind() == null
                ? "symbol"
                : row.kind().toLowerCase(Locale.ROOT);

        String where = " in "
                + codeSpan(row.filePath())
                + ", declared at line "
                + row.line();

        if (isTypeKind(row.kind()) || row.parent() == null) {

            return codeSpan(row.name())
                    + " is "
                    + article(kind)
                    + " "
                    + kind
                    + where;
        }

        return codeSpan(row.name())
                + " is "
                + article(kind)
                + " "
                + kind
                + " of "
                + codeSpan(row.parent())
                + where;
    }

    /**
     * Produces a Markdown inline code span for repository-controlled text.
     * <p>
     * Control characters are rendered as visible escape sequences.
     * The backtick delimiter is longer than any backtick sequence
     * inside the content.
     * <p>
     * Backslash escaping is not relied upon.
     */
    public static String codeSpan(String content) {

        StringBuilder visible = new StringBuilder();

        String value = content == null ? "" : content;

        for (int i = 0; i < value.length(); i++) {

            char c = value.charAt(i);

            switch (c) {

                case '\n' -> visible.append("\\n");

                case '\r' -> visible.append("\\r");

                case '\t' -> visible.append("\\t");

                default -> {

                    if (Character.isISOControl(c)
                            || c == 0x2028
                            || c == 0x2029) {

                        visible.append(
                                String.format(
                                        Locale.ROOT,
                                        "\\u%04x",
                                        (int) c
                                )
                        );

                    } else {
                        visible.append(c);
                    }
                }
            }
        }

        String text = visible.toString();

        int longest = 0;
        int current = 0;

        for (int i = 0; i < text.length(); i++) {

            if (text.charAt(i) == '`') {

                current++;
                longest = Math.max(longest, current);

            } else {
                current = 0;
            }
        }

        String delimiter = "`".repeat(longest + 1);

        /*
         * Padding preserves content that starts or ends with
         * a backtick under CommonMark code-span rules.
         */
        String padding =
                text.startsWith("`") || text.endsWith("`")
                        ? " "
                        : "";

        return delimiter
                + padding
                + text
                + padding
                + delimiter;
    }

    private static String article(String word) {

        return "aeiou".indexOf(word.charAt(0)) >= 0
                ? "an"
                : "a";
    }
}