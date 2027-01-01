package io.github.syedayan990.codesentinel.indexing;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class LanguageTest {

    @ParameterizedTest
    @CsvSource({
            "src/main/java/App.java, JAVA",
            "app/main.py, PYTHON",
            "web/index.js, JAVASCRIPT", "web/App.jsx, JAVASCRIPT", "lib/a.mjs, JAVASCRIPT", "lib/a.cjs, JAVASCRIPT",
            "web/api.ts, TYPESCRIPT", "web/View.TSX, TYPESCRIPT",
            "cmd/main.go, GO",
            "types/index.d.ts, OTHER", "pom.xml, OTHER", "README.md, OTHER", "app.yml, OTHER", "go.mod, OTHER",
            "main.rs, OTHER", "Makefile, OTHER"
    })
    void theLanguageComesFromTheExtension(String path, Language expected) {
        assertThat(Language.of(path)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"PYTHON, true", "JAVASCRIPT, true", "TYPESCRIPT, true", "GO, true", "JAVA, false", "OTHER, false"})
    void onlyTheNewLanguagesAreLineChunkedSources(Language language, boolean lineChunked) {
        assertThat(language.lineChunkedSource()).isEqualTo(lineChunked);
        assertThat(Language.of(null)).isEqualTo(Language.OTHER);
    }
}
