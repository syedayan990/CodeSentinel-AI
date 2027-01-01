package io.github.syedayan990.codesentinel.rag;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds the REPOSITORY MAP: a synthetic excerpt listing the packages of the authorized
 * repository with their top-level types (kind, name and Spring stereotype annotations) and the indexed non-Java
 * files. Used as excerpt [1] of an overview question so the model can describe structure and purpose from evidence.
 *
 * <p>Read-only, from {@code symbols} and {@code code_chunks} with the same repository AND owner filters as
 * retrieval ({@code repo_id = ? AND r.user_id = ?}). The map is never stored: it has the synthetic id
 * {@link #MAP_ID} ({@code -1}), path {@link #FILE_PATH}, chunk type {@link #CHUNK_TYPE} and lines {@code 0-0}; no
 * code path may use that id for a database lookup or write. Its citation has no URL. Content is repository data
 * (names and paths) and is treated as untrusted like every excerpt.
 */
@Component
public class RepoMapBuilder {

    public static final long MAP_ID = -1L;
    public static final String FILE_PATH = "repository-map";
    public static final String CHUNK_TYPE = "REPO_MAP";

    /** Approximate size cap of the map text. */
    static final int MAX_CHARS = 5000;
    /** Part of {@link #MAX_CHARS} reserved for the non-Java file list. */
    static final int FILES_BUDGET = 1500;

    private static final String TRUNCATION_LINE = "  ... (more types not shown)\n";

    static final int MAX_TYPES = 2000;
    static final int MAX_FILES = 500;

    /** Top-level types with the first line of their TYPE overview that lists annotations. */
    static final String TYPES_SQL = """
            SELECT s.name, s.kind, s.file_path,
                   (SELECT substring(c.content from 'Annotations: [^\\n]*')
                    FROM code_chunks c
                    WHERE c.repo_id = s.repo_id
                      AND c.file_path = s.file_path
                      AND c.chunk_type = 'TYPE'
                      AND c.symbol_name = s.name
                    LIMIT 1) AS annotations
            FROM symbols s
            JOIN repos r ON r.id = s.repo_id
            WHERE s.repo_id = ? AND r.user_id = ?
              AND s.parent_name IS NULL
              AND s.kind IN ('CLASS', 'INTERFACE', 'ENUM', 'RECORD', 'ANNOTATION', 'STRUCT', 'TYPE', 'NAMESPACE')
            ORDER BY s.file_path, s.line_number
            LIMIT ?
            """;

    /** Files with no top-level type: a file whose types are listed under its package is not listed again. */
    static final String FILES_SQL = """
            SELECT DISTINCT c.file_path
            FROM code_chunks c
            JOIN repos r ON r.id = c.repo_id
            WHERE c.repo_id = ? AND r.user_id = ?
              AND c.language <> 'java'
              AND NOT EXISTS (SELECT 1
                              FROM symbols s
                              WHERE s.repo_id = c.repo_id
                                AND s.file_path = c.file_path
                                AND s.parent_name IS NULL
                                AND s.kind IN ('CLASS', 'INTERFACE', 'ENUM', 'STRUCT', 'TYPE', 'NAMESPACE'))
            ORDER BY c.file_path
            LIMIT ?
            """;

    /** Annotations worth showing in the map (stereotypes and the base path of a controller). */
    private static final Pattern SHOWN_ANNOTATION = Pattern.compile(
            "@(?:SpringBootApplication|RestController|Controller|Service|Repository|Entity|Configuration"
                    + "|Component|ControllerAdvice|RestControllerAdvice|Table|EnableWebSecurity)\\b"
                    + "|@RequestMapping\\([^)]{0,120}\\)");

    record TypeRow(String name, String kind, String filePath, String annotations) {
    }

    private final JdbcTemplate jdbc;

    public RepoMapBuilder(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The map of this authorized repository, or empty when nothing is indexed. */
    public Optional<ScoredChunk> build(Long userId, Long repoId) {
        List<TypeRow> types = jdbc.query(TYPES_SQL, (rs, n) -> new TypeRow(rs.getString("name"),
                rs.getString("kind"), rs.getString("file_path"), rs.getString("annotations")),
                repoId, userId, MAX_TYPES);
        List<String> files = jdbc.queryForList(FILES_SQL, String.class, repoId, userId, MAX_FILES);
        String text = render(types == null ? List.of() : types, files == null ? List.of() : files);
        if (text == null) {
            return Optional.empty();
        }
        return Optional.of(scored(text));
    }

    /** The map as an excerpt: id {@link #MAP_ID}, never a database row. */
    static ScoredChunk scored(String text) {
        RetrievedChunk chunk = new RetrievedChunk(MAP_ID, FILE_PATH, null, CHUNK_TYPE, 0, 0, text, null);
        return new ScoredChunk(chunk, 0.0, null, null);
    }

    /** True for the synthetic map excerpt. */
    public static boolean isMap(RetrievedChunk chunk) {
        return chunk != null && (chunk.id() == MAP_ID || CHUNK_TYPE.equals(chunk.chunkType()));
    }

    static String render(List<TypeRow> types, List<String> files) {
        if (types.isEmpty() && files.isEmpty()) {
            return null;
        }
        String fileSection = fileSection(files);
        int typeBudget = MAX_CHARS - fileSection.length() - TRUNCATION_LINE.length();

        StringBuilder sb = new StringBuilder(
                "Repository map (generated from the index: packages with their top-level types, then indexed "
                        + "non-Java files)\n");

        Map<String, List<TypeRow>> byPackage = new LinkedHashMap<>();
        for (TypeRow t : types) {
            byPackage.computeIfAbsent(packageOf(t.filePath()), k -> new ArrayList<>()).add(t);
        }
        List<Map.Entry<String, List<TypeRow>>> packages = new ArrayList<>(byPackage.entrySet());
        packages.sort(Comparator.comparingInt((Map.Entry<String, List<TypeRow>> e) -> priority(e.getKey(), e.getValue()))
                .thenComparing(Map.Entry::getKey));

        boolean truncated = false;
        outer:
        for (Map.Entry<String, List<TypeRow>> p : packages) {
            String header = "package " + p.getKey() + "\n";
            if (sb.length() + header.length() > typeBudget) {
                truncated = true;
                break;
            }
            sb.append(header);
            for (TypeRow t : p.getValue()) {
                String line = "  " + t.kind() + " " + simpleName(t.name()) + fileName(t.filePath())
                        + shownAnnotations(t.annotations()) + "\n";
                if (sb.length() + line.length() > typeBudget) {
                    truncated = true;
                    break outer;
                }
                sb.append(line);
            }
        }
        if (truncated) {
            sb.append(TRUNCATION_LINE);
        }
        sb.append(fileSection);
        return sb.toString().strip();
    }

    private static String fileSection(List<String> files) {
        if (files.isEmpty()) {
            return "";
        }
        List<String> ordered = new ArrayList<>(files);
        ordered.sort(Comparator.comparingInt(RepoMapBuilder::fileImportance).thenComparing(Comparator.naturalOrder()));
        StringBuilder sb = new StringBuilder("Indexed non-Java files:\n");
        int shown = 0;
        for (String f : ordered) {
            String line = "  " + f + "\n";
            if (sb.length() + line.length() > FILES_BUDGET) {
                sb.append("  ... (").append(ordered.size() - shown).append(" more)\n");
                break;
            }
            sb.append(line);
            shown++;
        }
        return sb.toString();
    }

    /** The Python, Node and Go counterparts of a Maven or Gradle build file. */
    private static final Set<String> PROJECT_FILES =
            Set.of("pyproject.toml", "setup.cfg", "requirements.txt", "package.json", "go.mod");

    /** README, build and project files, application config and migrations first. */
    static int fileImportance(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        String base = lower.substring(lower.lastIndexOf('/') + 1);
        if (base.startsWith("readme")) {
            return 0;
        }
        if (base.equals("pom.xml") || base.startsWith("build.gradle") || base.startsWith("settings.gradle")
                || PROJECT_FILES.contains(base)) {
            return 1;
        }
        if (base.startsWith("application") || base.startsWith("bootstrap")) {
            return 2;
        }
        if (lower.contains("/migration/") || lower.endsWith(".sql")) {
            return 3;
        }
        if (base.startsWith("dockerfile") || base.startsWith("docker-compose")) {
            return 4;
        }
        return 5;
    }

    /** The main application class's package, then controllers, services, config, then the rest. */
    static int priority(String pkg, List<TypeRow> types) {
        String all = types.stream().map(t -> t.annotations() == null ? "" : t.annotations())
                .reduce("", (a, b) -> a + " " + b);
        String lowerPkg = pkg.toLowerCase(Locale.ROOT);
        if (all.contains("@SpringBootApplication")) {
            return 0;
        }
        if (all.contains("@RestController") || all.contains("@Controller") || lowerPkg.contains("controller")
                || lowerPkg.endsWith(".web") || lowerPkg.endsWith(".api")) {
            return 1;
        }
        if (all.contains("@Service") || lowerPkg.contains("service")) {
            return 2;
        }
        if (all.contains("@Configuration") || lowerPkg.contains("config")) {
            return 3;
        }
        return 4;
    }

    private static String shownAnnotations(String annotationsLine) {
        if (annotationsLine == null || annotationsLine.isBlank()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        Matcher m = SHOWN_ANNOTATION.matcher(annotationsLine);
        while (m.find()) {
            sb.append(' ').append(m.group());
        }
        return sb.toString();
    }

    /**
     * A Java type's file is named after it. In the other languages a file holds any number of types under any name,
     * so the file is shown here, and its types stand in for that file's line in the file list.
     */
    private static String fileName(String filePath) {
        if (filePath == null || filePath.endsWith(".java")) {
            return "";
        }
        return " (" + filePath.substring(filePath.replace('\\', '/').lastIndexOf('/') + 1) + ")";
    }

    private static String simpleName(String name) {
        return name == null ? "?" : name.substring(name.lastIndexOf('.') + 1);
    }

    /** {@code src/main/java/com/acme/owner/Owner.java} gives {@code com.acme.owner}; other layouts give the folder. */
    static String packageOf(String filePath) {
        if (filePath == null) {
            return "(default)";
        }
        String p = filePath.replace('\\', '/');
        int slash = p.lastIndexOf('/');
        String dir = slash < 0 ? "" : p.substring(0, slash);
        for (String root : List.of("src/main/java/", "src/test/java/", "src/main/kotlin/", "src/")) {
            int i = dir.indexOf(root);
            if (i >= 0) {
                String rest = dir.substring(i + root.length());
                return rest.isEmpty() ? "(default)" : rest.replace('/', '.');
            }
            if (dir.equals(root.substring(0, root.length() - 1))) {
                return "(default)";
            }
        }
        return dir.isEmpty() ? "(default)" : dir.replace('/', '.');
    }
}
