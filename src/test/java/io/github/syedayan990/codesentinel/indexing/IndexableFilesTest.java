package io.github.syedayan990.codesentinel.indexing;

import io.github.syedayan990.codesentinel.indexing.IndexableFiles.Chunking;
import io.github.syedayan990.codesentinel.indexing.IndexableFiles.Group;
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
            "src/main/java/com/acme/out/Writer.java",
            "script.py", "index.ts", "app/main.py", "web/src/index.js", "web/src/App.jsx", "lib/util.mjs",
            "lib/util.cjs", "web/src/api.ts", "web/src/View.tsx", "cmd/server/main.go",
            "pyproject.toml", "requirements.txt", "setup.cfg", "go.mod",
            "src/main/resources/static/js/app.js",           // a Java web app's own script
            "src/main/resources/static/js/chartPage.js", "src/main/resources/static/js/reactions.js",
            "env/prod.yml", "third_party/README.md", "vendor/README.md", "coverage/summary.json"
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
            "logo.png", "lib/app.jar", "Main.class", "archive.zip", "main.rs", "app.rb", "notes.txt",
            "src/test/java/AppTest.java", "src/test/resources/application.yml", "module/test/Helper.java",
            // dependency, build and tool directories of the new languages
            "frontend/node_modules/react/index.js", "venv/lib/site.py", ".venv/lib/x.py", "env/lib/x.py",
            "app/__pycache__/m.py", ".mypy_cache/x.py", ".pytest_cache/x.py", ".tox/py/x.py", "web/dist/app.js",
            "build/app.js", "out/app.js", "web/.next/server.js", ".nuxt/app.js", "coverage/lcov-report/sorter.js",
            "vendor/github.com/x/y.go", "third_party/lib.py",
            // generated, bundled and declaration files, lockfiles and source maps
            "web/app.min.mjs", "web/app.bundle.js", "types/index.d.ts", "api/service.pb.go", "api/service_pb2.py",
            "web/api.generated.ts", "go.sum", "web/app.js.map",
            // third-party scripts copied into a Java web app
            "src/main/resources/static/js/jquery-3.7.1.js", "src/main/resources/static/lib/anything.js",
            "src/main/webapp/plugins/x.js", "src/main/resources/public/js/popper.js",
            "backend/src/main/webapp/js/chart.umd.js", "src/main/resources/static/js/chart.umd.js",
            "src/main/resources/static/js/react.production.min.js", "src/main/resources/static/js/vue_runtime.js",
            // tests of the new languages, excluded by default like Java tests
            "tests/test_app.py", "app/test_models.py", "app/models_test.py", "conftest.py", "pkg/server_test.go",
            "web/src/App.test.tsx", "web/src/api.spec.ts", "web/__tests__/x.js", "spec/helper.js"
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
        // Tiers: config is tier 2 wherever it lives, SQL tier 4, every non-test Java file tier 1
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

    @Test
    void newLanguageSourcesArePythonOrBraceChunkedMainSourcesAndCarryTheirLanguage() {
        assertKind("app/main.py", Chunking.PYTHON, "python", "LINES", Group.MAIN_SOURCES);
        assertKind("web/src/index.js", Chunking.BRACES, "javascript", "LINES", Group.MAIN_SOURCES);
        assertKind("web/src/View.tsx", Chunking.BRACES, "typescript", "LINES", Group.MAIN_SOURCES);
        assertKind("cmd/server/main.go", Chunking.BRACES, "go", "LINES", Group.MAIN_SOURCES);
        assertKind("pyproject.toml", Chunking.LINES, "toml", "CONFIG", Group.BUILD_AND_CONFIG);
        assertKind("go.mod", Chunking.LINES, "gomod", "CONFIG", Group.BUILD_AND_CONFIG);
        assertThat(policy.classify("web/src/View.tsx").orElseThrow().sourceLanguage()).isEqualTo(Language.TYPESCRIPT);
        // Java and config keep their kinds and say so
        assertThat(policy.classify("src/main/java/App.java").orElseThrow().sourceLanguage()).isEqualTo(Language.JAVA);
        assertThat(policy.classify("pom.xml").orElseThrow().sourceLanguage()).isEqualTo(Language.OTHER);
    }

    @Test
    void newLanguageTestsComeBackWithIncludeTestsInTheirOwnTierAfterSources() {
        for (String path : List.of("tests/test_app.py", "app/models_test.py", "pkg/server_test.go",
                "web/src/App.test.tsx", "web/__tests__/x.js")) {
            assertThat(policy.isIndexable(path)).as(path).isFalse();
            assertThat(withTests.classify(path).orElseThrow().group()).as(path).isEqualTo(Group.TESTS);
        }
        // Java tests keep today's place among the sources
        assertThat(withTests.classify("src/test/java/AppTest.java").orElseThrow().group())
                .isEqualTo(Group.MAIN_SOURCES);
        // include-tests never brings back dependencies or generated code
        assertThat(withTests.isIndexable("node_modules/x/x.test.js")).isFalse();
        assertThat(withTests.isIndexable("tests/api_pb2.py")).isFalse();
    }

    @Test
    void aMixedRepositoryIsOrderedTheSameWayEveryTimeWithSourcesFirst() {
        // as GitHub lists it: sorted by path
        List<String> tree = List.of(
                "README.md", "backend/pom.xml", "backend/src/main/java/App.java", "backend/src/main/java/Svc.java",
                "go.mod", "pkg/server.go", "pkg/server_test.go", "tools/gen.py", "web/package.json",
                "web/src/App.tsx", "web/src/App.test.tsx", "web/src/api.ts");
        List<String> ordered = withTests.ordered(tree, Function.identity());

        assertThat(ordered).containsExactly(
                "backend/src/main/java/App.java", "pkg/server.go", "tools/gen.py", "web/src/App.tsx",
                "backend/src/main/java/Svc.java", "web/src/api.ts",
                "pkg/server_test.go", "web/src/App.test.tsx",
                "backend/pom.xml", "go.mod", "web/package.json",
                "README.md");
        assertThat(withTests.ordered(tree, Function.identity())).isEqualTo(ordered);
    }

    @Test
    void generatedOrMinifiedNewLanguageContentIsSkippedButOneLongStringIsNot() {
        String goGenerated = "// Code generated by protoc-gen-go. DO NOT EDIT.\npackage api\n";
        assertThat(policy.skipsContent("api/types.go", goGenerated)).isTrue();
        assertThat(policy.skipsContent("web/schema.ts", "/**\n * @generated\n */\nexport type A = string;\n")).isTrue();
        assertThat(policy.skipsContent("api/x.py", "# Generated by the protocol buffer compiler.  DO NOT EDIT!\n"))
                .isTrue();
        String minified = ("var a=function(b){return b+1};".repeat(60) + "\n").repeat(3);
        assertThat(policy.skipsContent("web/app.js", minified)).isTrue();

        // hand-written source with one inline SVG: longest line over 1,000 but the average is short
        String svg = "const LOGO = '<svg>" + "M0 0L10 10 ".repeat(150) + "</svg>';\n";
        String handWritten = "import React from 'react';\n\n" + svg
                + "export function Logo() {\n  return LOGO;\n}\n".repeat(40);
        assertThat(policy.skipsContent("web/src/Logo.tsx", handWritten)).isFalse();
        // a marker below the first lines is ordinary text
        assertThat(policy.skipsContent("app/notes.py", "x = 1\n".repeat(20) + "# generated, do not edit\n")).isFalse();
        // Java and config are never checked
        assertThat(policy.skipsContent("App.java", "// @generated\nclass App {}\n")).isFalse();
        assertThat(policy.skipsContent("app.yml", ("k: " + "v".repeat(1500) + "\n").repeat(3))).isFalse();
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
        // tier order, path order within a tier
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
