package in.CodeSentinel.CodeSentinel_AI.indexing;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * The one policy that decides which repository files are indexed, how they are chunked and in which order they are
 * taken before the {@code max-files} cap. Shared by {@link RepoIndexer} (full index) and {@link IncrementalIndexer}
 * (webhook diff) so the two can never drift.
 *
 * <p><b>Included:</b> {@code .java}; {@code README*} and other {@code .md}; {@code .yml}/{@code .yaml}/{@code
 * .properties}; {@code .sql}; {@code pom.xml} and other {@code .xml}; {@code *.gradle}, {@code *.gradle.kts},
 * {@code settings.gradle*}; {@code Dockerfile}; {@code docker-compose*.yml}; {@code .json} of at most
 * {@link #MAX_JSON_BYTES}.
 *
 * <p><b>Always excluded</b> (credentials and noise): {@code .env} files, key stores and keys, {@code
 * application-local.*}, anything under {@code secrets/}, file names containing {@code credential}, {@code secret} or
 * {@code password}, lockfiles, minified files, dependency / build-output / IDE / VCS / generated directories, and
 * anything over {@code max-file-bytes}. Test sources ({@code src/test/**} and any {@code test/} directory) are
 * excluded unless {@code app.indexing.include-tests=true}. Everything not on the include list (binaries, images,
 * archives, other languages) is excluded.
 *
 * <p>Pure and deterministic; paths are repository-relative with {@code /} separators (as GitHub returns them).
 */
public final class IndexableFiles {

    /** JSON files are only useful when small (configuration, manifests); larger ones are data. */
    public static final long MAX_JSON_BYTES = 50_000;

    /** How a file is chunked: Java AST, Markdown sections, or line windows. */
    public enum Chunking { JAVA, MARKDOWN, LINES }

    /**
     * Ordering tier before the {@code max-files} cap; lower first (Phase J): source code, then build and
     * configuration files, then README and docs, then SQL and everything else.
     */
    public enum Group { MAIN_SOURCES, BUILD_AND_CONFIG, DOCS, OTHER }

    /**
     * What the indexer needs to know about one included file.
     *
     * @param language  stored in {@code code_chunks.language} (at most 20 characters)
     * @param chunkType {@code DOC}, {@code CONFIG} or {@code LINES}; Java files get {@code TYPE}/{@code METHOD}
     *                  from the AST chunker instead
     */
    public record FileKind(Chunking chunking, String language, String chunkType, Group group) {
    }

    /** Directories that are never indexed, wherever they appear. */
    private static final Set<String> ALWAYS_EXCLUDED_DIRS = Set.of(
            "node_modules", ".git", ".idea", ".vscode", "generated", "generated-sources",
            "generated-test-sources", "secrets", "bower_components", ".gradle", ".mvn");

    /**
     * Build-output directories. Excluded only outside a {@code src/} tree, so a Java package named {@code build} or
     * {@code out} under {@code src/main/java} is still indexed.
     */
    private static final Set<String> BUILD_OUTPUT_DIRS = Set.of("target", "build", "dist", "out");

    private static final Set<String> LOCKFILES = Set.of(
            "package-lock.json", "yarn.lock", "pnpm-lock.yaml", "npm-shrinkwrap.json", "composer.lock",
            "gemfile.lock", "cargo.lock", "poetry.lock", "gradle.lockfile");

    private static final Set<String> KEY_EXTENSIONS = Set.of(".pem", ".key", ".p12", ".pfx", ".jks", ".keystore",
            ".crt", ".cer", ".der");

    private static final List<String> SENSITIVE_NAME_PARTS = List.of("credential", "secret", "password");

    private final boolean includeTests;
    private final long maxFileBytes;

    public IndexableFiles(boolean includeTests, long maxFileBytes) {
        this.includeTests = includeTests;
        this.maxFileBytes = maxFileBytes;
    }

    public static IndexableFiles of(IndexingProperties props) {
        return new IndexableFiles(props.includeTests(), props.maxFileBytes());
    }

    public boolean includeTests() {
        return includeTests;
    }

    /**
     * The kind of an included file, or empty when the path is excluded by the policy. Size is NOT checked here
     * (see {@link #withinSize}); a diff entry has no size until its content is fetched.
     */
    public Optional<FileKind> classify(String path) {
        if (path == null || path.isBlank()) {
            return Optional.empty();
        }
        String p = path.replace('\\', '/');
        String[] segments = p.split("/");
        String name = segments[segments.length - 1];
        String lower = name.toLowerCase(Locale.ROOT);

        if (excludedDirectory(segments) || sensitiveName(lower) || LOCKFILES.contains(lower) || minified(lower)) {
            return Optional.empty();
        }
        if (!includeTests && isTestPath(segments)) {
            return Optional.empty();
        }

        // Phase J tiers: every (non-test) source file is tier 1, every build/config file tier 2, wherever it lives.
        Group configGroup = Group.BUILD_AND_CONFIG;

        if (lower.endsWith(".java")) {
            return Optional.of(new FileKind(Chunking.JAVA, "java", null, Group.MAIN_SOURCES));
        }
        if (lower.startsWith("readme")) {
            boolean md = lower.endsWith(".md") || lower.endsWith(".markdown");
            if (md || !lower.contains(".") || lower.endsWith(".txt") || lower.endsWith(".rst")
                    || lower.endsWith(".adoc")) {
                return Optional.of(new FileKind(Chunking.MARKDOWN, md ? "markdown" : "text", "DOC", Group.DOCS));
            }
        }
        if (lower.endsWith(".md") || lower.endsWith(".markdown")) {
            return Optional.of(new FileKind(Chunking.MARKDOWN, "markdown", "DOC", Group.DOCS));
        }
        if (lower.endsWith(".yml") || lower.endsWith(".yaml")) {
            return Optional.of(new FileKind(Chunking.LINES, "yaml", "CONFIG", configGroup));
        }
        if (lower.endsWith(".properties")) {
            return Optional.of(new FileKind(Chunking.LINES, "properties", "CONFIG", configGroup));
        }
        if (lower.endsWith(".xml")) {
            return Optional.of(new FileKind(Chunking.LINES, "xml", "CONFIG", configGroup));
        }
        if (lower.endsWith(".gradle") || lower.endsWith(".gradle.kts") || lower.startsWith("settings.gradle")) {
            return Optional.of(new FileKind(Chunking.LINES, "gradle", "CONFIG", configGroup));
        }
        if (lower.equals("dockerfile") || lower.startsWith("dockerfile.") || lower.endsWith(".dockerfile")) {
            return Optional.of(new FileKind(Chunking.LINES, "dockerfile", "CONFIG", configGroup));
        }
        if (lower.endsWith(".json")) {
            return Optional.of(new FileKind(Chunking.LINES, "json", "CONFIG", configGroup));
        }
        if (lower.endsWith(".sql")) {
            return Optional.of(new FileKind(Chunking.LINES, "sql", "LINES", Group.OTHER));
        }
        return Optional.empty();
    }

    /** True when the path is included by the policy (size not considered). */
    public boolean isIndexable(String path) {
        return classify(path).isPresent();
    }

    /**
     * Size limit of an included file: {@link #MAX_JSON_BYTES} for JSON (never more than {@code max-file-bytes}),
     * {@code max-file-bytes} for everything else. A null size (unknown) passes; callers re-check after fetching.
     */
    public boolean withinSize(String path, Long sizeBytes) {
        if (sizeBytes == null) {
            return true;
        }
        return sizeBytes <= limitFor(path);
    }

    long limitFor(String path) {
        String lower = path == null ? "" : path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".json") ? Math.min(MAX_JSON_BYTES, maxFileBytes) : maxFileBytes;
    }

    /**
     * Deterministic ordering before the {@code max-files} cap (Phase J). Tiers first ({@link Group}: source code,
     * build and configuration, README and docs, then SQL and the rest). Within a tier files are NOT taken in path
     * order: they are spread round-robin across top-level directories (modules), and within a module round-robin
     * across directories (packages), so a cap never drops a whole module or package because of alphabetical order.
     * Inside one directory the input order is kept.
     */
    public <T> List<T> ordered(List<T> files, Function<T, String> pathOf) {
        Map<Group, List<T>> byTier = new EnumMap<>(Group.class);
        for (T f : files) {
            Group g = classify(pathOf.apply(f)).map(FileKind::group).orElse(Group.OTHER);
            byTier.computeIfAbsent(g, k -> new ArrayList<>()).add(f);
        }
        List<T> out = new ArrayList<>(files.size());
        for (Group g : Group.values()) {
            List<T> tier = byTier.get(g);
            if (tier != null) {
                out.addAll(spread(tier, pathOf));
            }
        }
        return out;
    }

    /** Round-robin across modules (first path segment), each module round-robin across its directories. */
    static <T> List<T> spread(List<T> files, Function<T, String> pathOf) {
        Map<String, Map<String, List<T>>> modules = new LinkedHashMap<>();
        for (T f : files) {
            String p = String.valueOf(pathOf.apply(f)).replace('\\', '/');
            int first = p.indexOf('/');
            int last = p.lastIndexOf('/');
            String module = first < 0 ? "" : p.substring(0, first);
            String dir = last < 0 ? "" : p.substring(0, last);
            modules.computeIfAbsent(module, k -> new LinkedHashMap<>())
                    .computeIfAbsent(dir, k -> new ArrayList<>()).add(f);
        }
        List<List<T>> perModule = new ArrayList<>(modules.size());
        for (Map<String, List<T>> dirs : modules.values()) {
            perModule.add(interleave(new ArrayList<>(dirs.values())));
        }
        return interleave(perModule);
    }

    /** One element from each list in turn until all are used up. */
    private static <T> List<T> interleave(List<List<T>> lists) {
        List<T> out = new ArrayList<>();
        for (int i = 0; ; i++) {
            boolean any = false;
            for (List<T> l : lists) {
                if (i < l.size()) {
                    out.add(l.get(i));
                    any = true;
                }
            }
            if (!any) {
                return out;
            }
        }
    }

    // ------------------------------------------------------------------ rules

    private static boolean excludedDirectory(String[] segments) {
        boolean insideSrc = false;
        for (int i = 0; i < segments.length - 1; i++) {
            String s = segments[i].toLowerCase(Locale.ROOT);
            if (ALWAYS_EXCLUDED_DIRS.contains(s)) {
                return true;
            }
            if (!insideSrc && BUILD_OUTPUT_DIRS.contains(s)) {
                return true;
            }
            if (s.equals("src")) {
                insideSrc = true;
            }
        }
        return false;
    }

    private static boolean sensitiveName(String lowerName) {
        if (lowerName.equals(".env") || lowerName.startsWith(".env.") || lowerName.endsWith(".env")) {
            return true;
        }
        if (lowerName.startsWith("application-local.")) {
            return true;
        }
        for (String ext : KEY_EXTENSIONS) {
            if (lowerName.endsWith(ext)) {
                return true;
            }
        }
        for (String part : SENSITIVE_NAME_PARTS) {
            if (lowerName.contains(part)) {
                return true;
            }
        }
        return false;
    }

    private static boolean minified(String lowerName) {
        return lowerName.contains(".min.");
    }

    private static boolean isTestPath(String[] segments) {
        for (int i = 0; i < segments.length - 1; i++) {
            if (segments[i].equalsIgnoreCase("test")) {
                return true;            // src/test/** and any **/test/** directory
            }
        }
        return false;
    }
}
