package io.github.syedayan990.codesentinel.rag;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Classifies the words of a question for the not-found gate ({@link NotFoundGate}).
 * Pure, no database access. This is the only place the gate's word classes are defined.
 *
 * <p>Every token falls into exactly one class:
 * <ul>
 *   <li><b>stop word</b>: {@link KeywordQueryBuilder#STOP_WORDS} plus {@link #EXTRA_STOP_WORDS};</li>
 *   <li><b>generic word</b>: {@link #GENERIC_WORDS}, general English / software vocabulary that
 *       says nothing about a specific repository;</li>
 *   <li><b>literal</b>: code- or string-shaped text (backticks, quotes, {@code _ - . / :},
 *       letters mixed with digits, ALL-CAPS of 3+); see {@link Literal};</li>
 *   <li><b>content word</b>: any other alphabetic token of 3+ characters.</li>
 * </ul>
 *
 * <p>Tokenisation mirrors the index ({@code codesentinel_code_search_text} in V4 plus the
 * {@code simple} text-search config): camelCase boundaries are split, {@code _ . /} and other
 * non-alphanumerics separate words, everything is lower-cased, nothing is stemmed.
 */
final class QueryTerms {

    /** Bumped whenever the classification or normalisation rules change (part of the benchmark fingerprint). */
    static final String RULES_VERSION = "query-terms-v3";   // v3: _private, module.function, func/def names

    /** Function words not in the ranking stop list; they carry no repository meaning. */
    static final Set<String> EXTRA_STOP_WORDS = Set.of(
            "into", "onto", "whether", "including", "versus", "before", "after", "between", "during",
            "within", "without", "when", "then", "than", "there", "their", "they", "them", "here", "has",
            "have", "had", "been", "being", "any", "all", "each", "every", "some", "such", "other", "more",
            "most", "many", "much", "very", "also", "only", "just", "via", "per", "not", "yes", "else",
            "our", "your", "you", "his", "her", "out", "over", "under", "again", "both", "either",
            "neither", "while", "because", "too", "will", "shall", "may", "might", "must", "upon",
            "where", "whose", "whom", "used", "uses", "using", "get", "gets", "got", "happen", "happens",
            "happened", "work", "works", "worked", "working", "way", "ways");

    /**
     * General English and general software words. Chosen as a general vocabulary list, not
     * from any benchmark probe; matching them is never evidence that a question is about a
     * particular repository.
     */
    static final Set<String> GENERIC_WORDS = Set.of(
            "service", "services", "system", "systems", "model", "models", "product", "products",
            "data", "value", "values", "item", "items", "thing", "things", "object", "objects",
            "file", "files", "folder", "folders", "request", "requests", "response", "responses",
            "handle", "handles", "handled", "handling", "handler", "handlers", "process", "processes",
            "processed", "processing", "call", "calls", "called", "calling", "return", "returns",
            "returned", "multiple", "different", "same", "new", "old", "first", "last", "next",
            "api", "apis", "application", "applications", "app", "apps", "component", "components",
            "module", "modules", "feature", "features", "logic", "implement", "implements",
            "implemented", "implementation", "implementations", "function", "functions", "method",
            "methods", "class", "classes", "type", "types", "part", "parts", "based", "support",
            "supports", "supported", "user", "users", "client", "clients", "server", "servers",
            "make", "makes", "made", "create", "creates", "created", "update", "updates", "updated",
            "delete", "deletes", "deleted", "change", "changes", "changed", "set", "sets", "check",
            "checks", "checked", "run", "runs", "running", "use", "line", "lines", "number",
            "numbers", "name", "names", "list", "lists", "case", "cases", "example", "examples",
            "result", "results", "time", "times", "information", "info", "details", "detail",
            "mean", "means", "allow", "allows", "allowed", "need", "needs", "needed", "happen",
            "work", "flow", "flows", "step", "steps", "kind", "kinds", "good", "bad", "best");

    /** Words of this length or more get suffix stripping and prefix matching; shorter ones match exactly. */
    static final int PREFIX_MIN_LENGTH = 6;
    /** Minimum stem length left after stripping a suffix. */
    static final int MIN_STEM_LENGTH = 5;
    /** Suffixes stripped (first match only, in this order). */
    static final List<String> SUFFIXES = List.of("ing", "ed", "es", "s");

    private static final Pattern QUOTED = Pattern.compile("`([^`]+)`|\"([^\"]+)\"");
    private static final Pattern TOKEN = Pattern.compile("[^\\s]+");
    private static final Pattern EDGE_PUNCTUATION = Pattern.compile("^[\\p{Punct}&&[^`\"]]+|[\\p{Punct}&&[^`\"]]+$");
    private static final Pattern LITERAL_SHAPE = Pattern.compile(
            "[A-Za-z0-9]+(?:[_\\-./:][A-Za-z0-9]+)+"   // a_b, a-b, a.b, a/b, a:b
                    + "|(?=[A-Za-z0-9]*[A-Za-z])(?=[A-Za-z0-9]*\\d)[A-Za-z0-9]+"   // letters + digits
                    + "|[A-Z][A-Z0-9]{2,}");             // ALL CAPS, 3+

    /** A literal: original text and its index-tokenised parts (all of which must co-occur in one chunk). */
    record Literal(String text, List<String> parts) {

        /** Whole-word conjunction of all parts, e.g. {@code max & body & bytes}. */
        String tsQuery() {
            return String.join(" & ", parts);
        }
    }

    /** A content word: its normalised form and the tsquery term used to match it. */
    record ContentWord(String word, String tsQuery) {
    }

    private final List<Literal> literals;
    private final List<ContentWord> contentWords;

    private QueryTerms(List<Literal> literals, List<ContentWord> contentWords) {
        this.literals = List.copyOf(literals);
        this.contentWords = List.copyOf(contentWords);
    }

    List<Literal> literals() {
        return literals;
    }

    /** The R4 denominator: distinct normalised content words (common ones included). */
    List<ContentWord> contentWords() {
        return contentWords;
    }

    static boolean isStopOrGeneric(String lowerWord) {
        return KeywordQueryBuilder.STOP_WORDS.contains(lowerWord)
                || EXTRA_STOP_WORDS.contains(lowerWord)
                || GENERIC_WORDS.contains(lowerWord);
    }

    static QueryTerms of(String question) {

        if (question == null || question.isBlank()) {
            return new QueryTerms(List.of(), List.of());
        }

        Map<List<String>, Literal> literals = new LinkedHashMap<>();
        Set<String> excluded = new HashSet<>();

        // 1. Backticked or double-quoted text is literal as a whole.
        StringBuilder rest = new StringBuilder();
        Matcher quoted = QUOTED.matcher(question);
        int last = 0;
        while (quoted.find()) {
            rest.append(question, last, quoted.start()).append(' ');
            last = quoted.end();
            String text = quoted.group(1) != null ? quoted.group(1) : quoted.group(2);
            addLiteral(text, literals, excluded);
        }
        rest.append(question.substring(last));

        // 2. Code/string-shaped tokens in the remaining prose.
        List<String> proseTokens = new ArrayList<>();
        Matcher token = TOKEN.matcher(rest);
        while (token.find()) {
            String t = EDGE_PUNCTUATION.matcher(token.group()).replaceAll("");
            if (t.isEmpty()) {
                continue;
            }
            if (LITERAL_SHAPE.matcher(t).matches() || QuestionIdentifiers.isCodeShaped(t)) {
                addLiteral(t, literals, excluded);
            } else {
                proseTokens.add(t);
            }
        }

        // 3. Identifier parts recognised by the identifier lookup are not content words either. A $name is
        //    usually a framework property, not a declaration that lookup can find, so its words stay evidence.
        QuestionIdentifiers identifiers = QuestionIdentifiers.parse(question);
        for (String symbol : identifiers.symbols()) {
            if (!symbol.startsWith("$")) {
                excluded.addAll(parts(symbol));
            }
        }

        // 4. Content words: the rest, normalised and de-duplicated.
        Map<String, ContentWord> words = new LinkedHashMap<>();
        for (String t : proseTokens) {
            for (String w : parts(t)) {
                if (w.length() < 3 || !w.chars().allMatch(Character::isLetter)
                        || isStopOrGeneric(w) || excluded.contains(w)) {
                    continue;
                }
                ContentWord cw = normalise(w);
                words.putIfAbsent(cw.word(), cw);
            }
        }

        return new QueryTerms(new ArrayList<>(literals.values()), new ArrayList<>(words.values()));
    }

    private static void addLiteral(String text, Map<List<String>, Literal> literals, Set<String> excluded) {
        List<String> parts = new ArrayList<>(new LinkedHashSet<>(
                parts(text).stream().filter(p -> p.length() >= 2).toList()));
        if (parts.isEmpty()) {
            return;
        }
        excluded.addAll(parts);
        boolean meaningful = parts.stream().anyMatch(p -> !isStopOrGeneric(p));
        if (meaningful) {
            literals.putIfAbsent(parts, new Literal(text, parts));
        }
    }

    /** Same splitting as the index: camelCase boundaries, non-alphanumerics, lower case. */
    static List<String> parts(String text) {
        List<String> out = new ArrayList<>();
        for (String p : text.replaceAll("([a-z0-9])([A-Z])", "$1 $2")
                .toLowerCase(Locale.ROOT)
                .split("[^a-z0-9]+")) {
            if (!p.isEmpty()) {
                out.add(p);
            }
        }
        return out;
    }

    /**
     * Words of {@link #PREFIX_MIN_LENGTH}+ letters: strip one suffix if a stem of
     * {@link #MIN_STEM_LENGTH}+ remains, then prefix-match the stem. Shorter words match exactly.
     */
    static ContentWord normalise(String word) {
        if (word.length() < PREFIX_MIN_LENGTH) {
            return new ContentWord(word, word);
        }
        String stem = word;
        for (String suffix : SUFFIXES) {
            if (word.endsWith(suffix) && word.length() - suffix.length() >= MIN_STEM_LENGTH) {
                stem = word.substring(0, word.length() - suffix.length());
                break;
            }
        }
        return new ContentWord(stem, stem + ":*");
    }

    /** Stable description of the rules and word lists (benchmark fingerprint input). */
    static String rulesDescription() {
        return RULES_VERSION
                + "|stop=" + new TreeSet<>(KeywordQueryBuilder.STOP_WORDS)
                + "|extraStop=" + new TreeSet<>(EXTRA_STOP_WORDS)
                + "|generic=" + new TreeSet<>(GENERIC_WORDS)
                + "|prefixMin=" + PREFIX_MIN_LENGTH + "|stemMin=" + MIN_STEM_LENGTH + "|suffixes=" + SUFFIXES
                + "|literalShape=" + LITERAL_SHAPE.pattern();
    }
}
