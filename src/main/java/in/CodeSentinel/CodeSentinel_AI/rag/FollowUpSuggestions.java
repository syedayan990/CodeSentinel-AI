package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.rag.api.Citation;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Phase H: up to three follow-up questions under a found answer, built deterministically from what the answer cites.
 * No model call, no cost, nothing logged.
 *
 * <p>Only a symbol name or a file name is ever taken from the cited excerpts, and only when it passes a strict
 * identifier / file-name pattern (so no excerpt text, markup or instruction can get through). The repository map is
 * never a source. The language follows the question: Hinglish templates when it has Hinglish marker words
 * ({@link QuestionIntent#isHinglish}), English otherwise.
 */
public final class FollowUpSuggestions {

    public static final int MAX = 3;

    /** {@code Name}, {@code Owner.method} or {@code Outer.Inner.method}: identifier characters only. */
    private static final Pattern SYMBOL = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]{0,63}(?:\\.[A-Za-z_$][A-Za-z0-9_$]{0,63}){0,2}");
    /** A plain file name (no directories), e.g. {@code application.yml}, {@code compose.yaml}, {@code pom.xml}. */
    private static final Pattern FILE_NAME = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,79}");

    private static final Set<String> CODE_CHUNK_TYPES = Set.of(
            "TYPE", "METHOD", "CONSTRUCTOR", "CLASS", "INTERFACE", "ENUM", "RECORD", "FIELD");

    private FollowUpSuggestions() {
    }

    /** Suggestions from the chunks a found answer cites (in citation order). */
    public static List<String> forChunks(String question, QuestionIntent.Type type, List<RetrievedChunk> cited) {
        return forChunks(question, type, cited, List.of());
    }

    /**
     * Phase I: as {@link #forChunks(String, QuestionIntent.Type, List)}; {@code included} (every excerpt of the
     * prompt, the repository map among them) tells which other files share a cited file's name, so the suggestion
     * names it the way the Sources row does ("Analytics-Service/pom.xml").
     */
    public static List<String> forChunks(String question, QuestionIntent.Type type, List<RetrievedChunk> cited,
                                         List<RetrievedChunk> included) {
        boolean hinglish = QuestionIntent.isHinglish(question);
        Set<String> known = knownPaths(cited, included);
        List<String> candidates = new ArrayList<>();
        if (cited != null) {
            for (RetrievedChunk chunk : cited) {
                if (chunk == null || RepoMapBuilder.isMap(chunk)) {
                    continue;
                }
                String chunkType = chunk.chunkType() == null ? "" : chunk.chunkType().toUpperCase(Locale.ROOT);
                if (CODE_CHUNK_TYPES.contains(chunkType)) {
                    String symbol = safeSymbol(chunk.symbolName());
                    if (symbol != null) {
                        candidates.add(howDoes(symbol, hinglish));
                    }
                } else if ("CONFIG".equals(chunkType)) {
                    String file = fileLabel(chunk.filePath(), known);
                    if (file != null) {
                        candidates.add(configured(file, hinglish));
                    }
                }
            }
        }
        return pick(question, type, candidates, hinglish);
    }

    /** Suggestions from citations alone (symbol-index answers): each cited symbol. */
    public static List<String> forCitations(String question, QuestionIntent.Type type, List<Citation> citations) {
        boolean hinglish = QuestionIntent.isHinglish(question);
        List<String> candidates = new ArrayList<>();
        if (citations != null) {
            for (Citation c : citations) {
                if (c == null || Citation.isRepositoryMap(c)) {
                    continue;
                }
                String symbol = safeSymbol(c.symbol());
                if (symbol != null) {
                    candidates.add(howDoes(symbol, hinglish));
                }
            }
        }
        return pick(question, type, candidates, hinglish);
    }

    // ------------------------------------------------------------------ templates

    static String howDoes(String symbol, boolean hinglish) {
        return hinglish ? "`" + symbol + "` kaise kaam karta hai?" : "How does `" + symbol + "` work?";
    }

    static String configured(String file, boolean hinglish) {
        return hinglish ? "`" + file + "` me kya configure hai?" : "What is configured in `" + file + "`?";
    }

    static String architecture(boolean hinglish) {
        return hinglish ? "Is project ka architecture samjhao" : "Explain the architecture of this project";
    }

    // ------------------------------------------------------------------ selection

    /**
     * Distinct candidates, never the current question; after a non-overview answer at most two from the code, then
     * the architecture question.
     */
    private static List<String> pick(String question, QuestionIntent.Type type, List<String> candidates,
                                     boolean hinglish) {
        String asked = comparable(question);
        boolean addArchitecture = type != QuestionIntent.Type.OVERVIEW;
        int fromCode = addArchitecture ? MAX - 1 : MAX;
        Set<String> seen = new LinkedHashSet<>();
        List<String> out = new ArrayList<>();
        for (String c : candidates) {
            if (out.size() >= fromCode) {
                break;
            }
            String key = comparable(c);
            if (key.isEmpty() || key.equals(asked) || !seen.add(key)) {
                continue;
            }
            out.add(c);
        }
        if (addArchitecture && out.size() < MAX) {
            String a = architecture(hinglish);
            if (!comparable(a).equals(asked) && seen.add(comparable(a))) {
                out.add(a);
            }
        }
        return List.copyOf(out);
    }

    /** Lower case, letters and digits only: "How does `X` work?" equals "how does x work". */
    static String comparable(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", "");
    }

    static String safeSymbol(String symbol) {
        if (symbol == null) {
            return null;
        }
        String s = symbol.strip();
        return SYMBOL.matcher(s).matches() ? s : null;
    }

    /** A path as the map and excerpts know it: letters, digits, "_", ".", "-" and "/", never "..". */
    private static final Pattern SAFE_PATH = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_./-]{0,159}");

    /** Every file the prompt shows: cited and other excerpts, and the files the repository map lists. */
    static Set<String> knownPaths(List<RetrievedChunk> cited, List<RetrievedChunk> included) {
        Set<String> out = new LinkedHashSet<>();
        for (List<RetrievedChunk> list : List.of(cited == null ? List.<RetrievedChunk>of() : cited,
                included == null ? List.<RetrievedChunk>of() : included)) {
            for (RetrievedChunk c : list) {
                if (c == null) {
                    continue;
                }
                if (RepoMapBuilder.isMap(c)) {
                    for (String line : (c.content() == null ? "" : c.content()).split("\n")) {
                        String p = line.strip();
                        // the map's file list: one indented path per line
                        if (line.startsWith("  ") && !p.isEmpty() && !p.contains(" ") && p.contains(".")) {
                            out.add(p);
                        }
                    }
                } else if (c.filePath() != null) {
                    out.add(c.filePath());
                }
            }
        }
        return out;
    }

    /**
     * The file name, or (when another known file has the same name) the shortest path suffix that tells them apart,
     * like the Sources row. Null when the result is not a plain, safe path.
     */
    static String fileLabel(String path, Set<String> known) {
        String name = safeFileName(path);
        if (name == null || path == null) {
            return null;
        }
        String clean = path.strip().replace('\\', '/');
        List<String> sameName = known.stream().filter(p -> !p.equals(clean))
                .filter(p -> p.substring(p.lastIndexOf('/') + 1).equals(name)).toList();
        if (sameName.isEmpty()) {
            return name;
        }
        String[] parts = clean.split("/");
        for (int depth = 2; depth <= parts.length; depth++) {
            String suffix = String.join("/", java.util.Arrays.copyOfRange(parts, parts.length - depth, parts.length));
            boolean unique = sameName.stream().noneMatch(p -> p.equals(suffix) || p.endsWith("/" + suffix));
            if (unique) {
                return SAFE_PATH.matcher(suffix).matches() && !suffix.contains("..") ? suffix : null;
            }
        }
        return SAFE_PATH.matcher(clean).matches() && !clean.contains("..") ? clean : null;
    }

    static String safeFileName(String path) {
        if (path == null) {
            return null;
        }
        String name = path.strip();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        name = name.substring(slash + 1);
        return FILE_NAME.matcher(name).matches() ? name : null;
    }
}
