package io.github.syedayan990.codesentinel.indexing;

import java.util.Locale;

/** The programming language of a file, from its extension only. Config, docs and everything else are {@code OTHER}. */
public enum Language {
    JAVA, PYTHON, JAVASCRIPT, TYPESCRIPT, GO, OTHER;

    public static Language of(String path) {
        if (path == null) {
            return OTHER;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".java")) {
            return JAVA;
        }
        if (lower.endsWith(".py")) {
            return PYTHON;
        }
        if (lower.endsWith(".js") || lower.endsWith(".jsx") || lower.endsWith(".mjs") || lower.endsWith(".cjs")) {
            return JAVASCRIPT;
        }
        if (lower.endsWith(".d.ts")) {
            return OTHER;                       // type declarations describe a library, they are not its source
        }
        if (lower.endsWith(".ts") || lower.endsWith(".tsx")) {
            return TYPESCRIPT;
        }
        if (lower.endsWith(".go")) {
            return GO;
        }
        return OTHER;
    }

    /** Python, JavaScript, TypeScript and Go: indexed as line windows until they get chunkers of their own. */
    public boolean lineChunkedSource() {
        return this == PYTHON || this == JAVASCRIPT || this == TYPESCRIPT || this == GO;
    }
}
