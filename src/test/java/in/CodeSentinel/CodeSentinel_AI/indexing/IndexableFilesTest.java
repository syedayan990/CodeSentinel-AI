package in.CodeSentinel.CodeSentinel_AI.indexing;

import in.CodeSentinel.CodeSentinel_AI.indexing.IndexableFiles.Chunking;
import in.CodeSentinel.CodeSentinel_AI.indexing.IndexableFiles.Group;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/** AI/RAG fix issues 2 and 11: the shared indexing policy. Pure, no I/O. */
class IndexableFilesTest {

    private final IndexableFiles policy = new IndexableFiles(false, 200_000);
    private final IndexableFiles withTests = new IndexableFiles(true, 200_000);

    @ParameterizedTest
    @ValueSource(strings = {
            "src/main/java/com/acme/App.java",
            "README.md", "readme.MD", "README", "README.txt", "docs/guide.md", "CHANGELOG.markdown",
            "src/main/resources/application.yml", "docker-compose.yaml", "docker-compose.prod.yml",
            "src/main/resources/application.properties",
            "src/main/resources/db/migration/V1__init.sql",
            "pom.xml", "src/main/resources/logback.xml",
            "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts", "app/lib.gradle",
            "Dockerfile", "docker/Dockerfile.dev",
            "package.json", "config/tsconfig.json",
            "src/main/java/com/acme/build/Builder.java",     // a package named build under src/ is source
            "src/main/java/com/acme/out/Writer.java"
    })
    void included(String path) {
        assertThat(policy.isIndexable(path)).as(path).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            ".env", ".env.local", "config/prod.env", "deploy/.env.production",
            "certs/server.pem", "keys/id.key", "store.p12", "store.pfx", "keystore.jks",
            "src/main/resources/application-local.yml", "application-local.properties",
            "secrets/db.yml", "config/secrets/app.properties",
            "config/credentials.json", "my-secret.yml", "db-password.properties", "AWS_CREDENTIALS.md",
            "package-lock.json", "yarn.lock", "pnpm-lock.yaml",
            "frontend/node_modules/x/package.json", "target/classes/application.yml", "build/libs/app.jar",
            "dist/index.html", "out/production/App.java", ".git/config", ".idea/workspace.xml",
            ".vscode/settings.json", "target/generated-sources/Foo.java", "src/main/generated/Foo.java",
            "static/app.min.js", "static/app.min.json",
            "logo.png", "lib/app.jar", "Main.class", "archive.zip", "script.py", "index.ts", "notes.txt",
            "src/test/java/AppTest.java", "src/test/resources/application.yml", "module/test/Helper.java"
    })
    void excluded(String path) {
        assertThat(policy.isIndexable(path)).as(path).isFalse();
    }

    @Test
    void testsAreExcludedByDefaultAndIncludedWithIncludeTests() {
        for (String path : List.of("src/test/java/AppTest.java", "module/test/Helper.java",
                "src/test/resources/application.yml")) {
            assertThat(policy.isIndexable(path)).as(path).isFalse();
            assertThat(withTests.isIndexable(path)).as(path).isTrue();
        }
        // include-tests never brings back secrets or build output
        assertThat(withTests.isIndexable("src/test/resources/.env")).isFalse();
        assertThat(withTests.isIndexable("src/test/resources/secret-keys.yml")).isFalse();
        assertThat(withTests.isIndexable("target/test-classes/application.yml")).isFalse();
    }

    @Test
    void kindsSetLanguageChunkTypeAndChunking() {
        assertKind("src/main/java/App.java", Chunking.JAVA, "java", null, Group.MAIN_SOURCES);
        assertKind("README.md", Chunking.MARKDOWN, "markdown", "DOC", Group.DOCS);
        assertKind("README", Chunking.MARKDOWN, "text", "DOC", Group.DOCS);
        assertKind("docs/arch.md", Chunking.MARKDOWN, "markdown", "DOC", Group.DOCS);
        assertKind("pom.xml", Chunking.LINES, "xml", "CONFIG", Group.BUILD_AND_CONFIG);
        // Phase J tiers: config is tier 2 wherever it lives, SQL tier 4, every non-test Java file tier 1
        assertKind("src/main/resources/application.yml", Chunking.LINES, "yaml", "CONFIG", Group.BUILD_AND_CONFIG);
        assertKind("application.properties", Chunking.LINES, "properties", "CONFIG", Group.BUILD_AND_CONFIG);
        assertKind("build.gradle.kts", Chunking.LINES, "gradle", "CONFIG", Group.BUILD_AND_CONFIG);
        assertKind("Dockerfile", Chunking.LINES, "dockerfile", "CONFIG", Group.BUILD_AND_CONFIG);
        assertKind("package.json", Chunking.LINES, "json", "CONFIG", Group.BUILD_AND_CONFIG);
        assertKind("src/main/resources/db/migration/V1__init.sql", Chunking.LINES, "sql", "LINES",
                Group.OTHER);
        assertKind("schema.sql", Chunking.LINES, "sql", "LINES", Group.OTHER);
        assertKind("tools/Gen.java", Chunking.JAVA, "java", null, Group.MAIN_SOURCES);
    }

    private void assertKind(String path, Chunking chunking, String language, String chunkType, Group group) {
        IndexableFiles.FileKind k = policy.classify(path).orElseThrow();
        assertThat(k.chunking()).as(path).isEqualTo(chunking);
        assertThat(k.language()).as(path).isEqualTo(language);
        assertThat(k.chunkType()).as(path).isEqualTo(chunkType);
        assertThat(k.group()).as(path).isEqualTo(group);
        assertThat(k.language().length()).isLessThanOrEqualTo(20);   // code_chunks.language VARCHAR(20)
    }

    @Test
    void sizeLimitsJsonIsCappedAtFiftyKilobytes() {
        assertThat(policy.withinSize("package.json", 50_000L)).isTrue();
        assertThat(policy.withinSize("package.json", 50_001L)).isFalse();
        assertThat(policy.withinSize("App.java", 200_000L)).isTrue();
        assertThat(policy.withinSize("App.java", 200_001L)).isFalse();
        assertThat(policy.withinSize("App.java", null)).isTrue();   // unknown: re-checked after fetching
        // max-file-bytes below 50 KB also caps JSON
        assertThat(new IndexableFiles(false, 1000).withinSize("a.json", 1001L)).isFalse();
    }

    @Test
    void orderingIsSourceThenConfigThenDocsThenRestSpreadAcrossModules() {
        // Phase J (approved order change; was docs -> src/main -> config -> rest, path order within a group)
        List<String> tree = List.of(
                "a/Other.java", "pom.xml", "src/main/java/B.java", "docs/z.md", "src/main/java/A.java",
                "README.md", "Dockerfile", "notes/x.sql");
        List<String> ordered = policy.ordered(tree, Function.identity());
        assertThat(ordered).containsExactly(
                "a/Other.java", "src/main/java/B.java", "src/main/java/A.java",   // modules a, src in turn
                "pom.xml", "Dockerfile",
                "docs/z.md", "README.md",                                          // modules in first-seen order
                "notes/x.sql");
    }

    @Test
    void aModuleWithSixHundredFilesCannotCrowdOutTheOthersBeforeTheCap() {
        List<String> tree = new java.util.ArrayList<>();
        for (int i = 0; i < 600; i++) {
            tree.add(String.format("aaa-big/src/main/java/big/F%03d.java", i));
        }
        for (String m : List.of("billing", "gateway", "users")) {
            for (int i = 0; i < 10; i++) {
                tree.add(m + "/src/main/java/" + m + "/C" + i + ".java");
            }
        }
        List<String> capped = policy.ordered(tree, Function.identity()).subList(0, 500);
        for (String m : List.of("billing", "gateway", "users")) {
            assertThat(capped).as(m).filteredOn(p -> p.startsWith(m + "/")).hasSize(10);
        }
        assertThat(capped).filteredOn(p -> p.startsWith("aaa-big/")).hasSize(470);
        assertThat(capped).doesNotHaveDuplicates();
    }

    @Test
    void withinAModuleEveryPackageKeepsFilesAndOneDirectoryKeepsItsOrder() {
        List<String> tree = List.of(
                "src/main/java/a/A1.java", "src/main/java/a/A2.java", "src/main/java/a/A3.java",
                "src/main/java/b/B1.java", "src/main/java/c/C1.java");
        assertThat(policy.ordered(tree, Function.identity()).subList(0, 3)).containsExactly(
                "src/main/java/a/A1.java", "src/main/java/b/B1.java", "src/main/java/c/C1.java");
        assertThat(policy.ordered(tree, Function.identity())).hasSize(5)
                .containsSubsequence("src/main/java/a/A1.java", "src/main/java/a/A2.java", "src/main/java/a/A3.java");
    }

    @Test
    void blankOrNullPathsAreNotIndexable() {
        assertThat(policy.isIndexable(null)).isFalse();
        assertThat(policy.isIndexable(" ")).isFalse();
    }
}
