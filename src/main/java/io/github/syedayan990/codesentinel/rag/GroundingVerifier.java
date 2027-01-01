package io.github.syedayan990.codesentinel.rag;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic, evidence-based grounding check for model answers.
 *
 * <p>An answer is {@link Outcome#GROUNDED} only if all of the following hold:
 * <ol>
 *   <li>It cites at least one excerpt, and every cited number refers to an
 *       excerpt that was actually supplied.</li>
 *   <li>Every factual sentence (a sentence of 4+ words that is not a lead-in
 *       ending with ':') carries at least one valid citation.</li>
 *   <li>Every code identifier the sentence names (inline code, CamelCase,
 *       snake_case, {@code $names}, dotted names, calls such as {@code foo()}) appears as a
 *       whole word in the excerpts that sentence cites.</li>
 *   <li>Every non-trivial line of fenced code in the answer appears verbatim
 *       (whitespace-normalised) in a supplied excerpt.</li>
 * </ol>
 *
 * <p>This verifies that claims are tied to real, cited evidence and that named
 * code exists in that evidence. It is not semantic entailment: a sentence that
 * cites the right excerpt but misdescribes its behaviour can still pass.
 */
@Component
public class GroundingVerifier {

    public enum Outcome {
        GROUNDED,
        NO_CITATIONS,
        INVALID_CITATION,
        UNCITED_CLAIM,
        UNSUPPORTED_IDENTIFIER,
        UNSUPPORTED_CODE
    }

    private static final int MIN_CLAIM_WORDS = 4;

    private static final Pattern SENTENCE_BREAK = Pattern.compile("(?<=[.!?])\\s+");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    private static final Pattern CITATION_ONLY = Pattern.compile("^(?:\\[[\\d ,]+]\\s*)+[.!?]?$");
    /** Closing Markdown emphasis at the end of a sentence (** __ * _ and combinations). */
    private static final Pattern TRAILING_EMPHASIS = Pattern.compile("[*_]+$");
    private static final Pattern LIST_OR_HEADING_PREFIX = Pattern.compile("^(?:[-*+>]\\s+|\\d+[.)]\\s+|#{1,6}\\s+)+");

    /** Identifier-shaped tokens in prose: dotted, camelCase, PascalCase with an inner capital, snake_case, calls. */
    private static final Pattern PROSE_IDENTIFIER = Pattern.compile(
            "(?<![\\w$.])(?:"
                    + "[A-Za-z_$][\\w$]+(?:\\.[A-Za-z_$][\\w$]+)+"     // Foo.bar, com.x.Y
                    + "|[a-z][a-z0-9]*[A-Z][\\w$]*"                     // camelCase
                    + "|[A-Z][a-z0-9]+[A-Z][\\w$]*"                     // PascalCase with inner capital
                    + "|[A-Za-z][A-Za-z0-9]*_[\\w$]+"                   // snake_case / SCREAMING_SNAKE
                    + "|[A-Za-z_$][\\w$]*(?=\\(\\))"                    // call()
                    + "|\\$[A-Za-z_][\\w$]*"                            // $store
                    + ")(?![\\w$])"
    );

    /** Identifier tokens inside inline code spans. */
    private static final Pattern CODE_TOKEN = Pattern.compile("[A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)*");

    private static final Set<String> CODE_NOISE = Set.of(
            "abstract", "boolean", "break", "byte", "case", "catch", "char", "class", "const", "continue",
            "default", "do", "double", "else", "enum", "extends", "false", "final", "finally", "float", "for",
            "if", "implements", "import", "instanceof", "int", "interface", "long", "new", "null", "package",
            "private", "protected", "public", "record", "return", "short", "static", "super", "switch", "this",
            "throw", "throws", "true", "try", "var", "void", "while", "String", "Object", "List", "Map", "Set",
            "Optional", "Integer", "Long"
    );

    /*
     * Keywords and built-ins of the other indexed languages, the counterpart of the Java words above: "returns
     * `None`" or "`nil` on error" names no project identifier. They are ignored only in a sentence that cites an
     * excerpt of that language, so a Java answer is checked exactly as before.
     */
    private static final Set<String> PYTHON_NOISE = Set.of(
            "self", "cls", "None", "True", "False", "def", "lambda", "async", "await", "pass", "yield", "elif",
            "from", "with", "raise", "except", "assert", "del", "global", "nonlocal", "not", "and", "or", "is",
            "in", "as");
    private static final Set<String> GO_NOISE = Set.of(
            "func", "nil", "defer", "chan", "go", "range", "struct", "map", "select", "fallthrough", "goto", "iota",
            "error", "string", "bool", "rune", "byte", "int64", "float64", "any", "make", "len", "cap", "append",
            "copy", "delete", "close", "panic", "recover");
    private static final Set<String> SCRIPT_NOISE = Set.of(
            "undefined", "let", "function", "async", "await", "yield", "typeof", "export", "from", "of", "in",
            "as", "type", "readonly", "keyof", "unknown", "never", "number", "boolean");

    private final CitationExtractor citations;

    public GroundingVerifier(CitationExtractor citations) {
        this.citations = citations;
    }

    public Outcome verify(String answer, List<ScoredChunk> included) {
        return verify(answer, included, null);
    }

    /**
     * As {@link #verify(String, List)}, with the answer-policy gap line ({@link GapLine}, "Not shown in the indexed
     * code: ...") exempt from the citation rule. Its check is light: every code identifier it names must
     * appear in the question (the user's own words) or somewhere in the supplied excerpts; an identifier from
     * nowhere is an invented one ({@link Outcome#UNSUPPORTED_IDENTIFIER}).
     *
     * @param question the user's question, or null when unknown (then gap-line identifiers must be in the excerpts)
     */
    public Outcome verify(String answer, List<ScoredChunk> included, String question) {

        int n = included == null ? 0 : included.size();

        if (answer == null || answer.isBlank() || n == 0) {
            return Outcome.NO_CITATIONS;
        }

        List<Integer> cited = citations.allCitedIds(answer);
        if (cited.isEmpty()) {
            return Outcome.NO_CITATIONS;
        }
        for (int id : cited) {
            if (id < 1 || id > n) {
                return Outcome.INVALID_CITATION;
            }
        }

        if (!fencedCodeIsSupported(answer, included)) {
            return Outcome.UNSUPPORTED_CODE;
        }

        List<String> gaps = GapLine.gapLines(answer);
        if (!gaps.isEmpty()) {
            String anyEvidence = evidenceText(included, allIds(n));
            Set<String> anyNoise = languageNoise(included, allIds(n));
            for (String gap : gaps) {
                for (String identifier : identifiersIn(gap, anyNoise)) {
                    if (!mentions(anyEvidence, identifier) && (question == null || !mentions(question, identifier))) {
                        return Outcome.UNSUPPORTED_IDENTIFIER;
                    }
                }
            }
        }

        String prose = GapLine.withoutGapLines(MarkdownCode.withoutFencedBlocks(answer));
        for (Claim claim : claims(prose, n)) {

            if (claim.ids.isEmpty()) {
                return Outcome.UNCITED_CLAIM;
            }

            String evidence = evidenceText(included, claim.ids);
            for (String identifier : identifiersIn(claim.text, languageNoise(included, claim.ids))) {
                if (!mentions(evidence, identifier)) {
                    return Outcome.UNSUPPORTED_IDENTIFIER;
                }
            }
        }

        return Outcome.GROUNDED;
    }

    private record Claim(String text, Set<Integer> ids) {
    }

    /** A Markdown heading line: its text after the hashes. */
    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s+(.*)$");
    /** A line (or list item) that is only bold text, optionally with a colon inside or after the emphasis. */
    private static final Pattern BOLD_ONLY = Pattern.compile("^(?:[-*+]\\s+|\\d+[.)]\\s+)?\\*\\*([^*]+)\\*\\*\\s*:?$");
    /** A table separator row: | --- | :---: | (two or more dashes per cell). */
    private static final Pattern TABLE_SEPARATOR = Pattern.compile("^\\|?(?:\\s*:?-{2,}:?\\s*\\|)+\\s*:?-{0,}:?\\s*$");

    /**
     * Section labels the answer shapes ask for ({@code PromptBuilder.ANSWER_SHAPES}) and other common ones. A heading
     * or bold-only line is a label (not a claim) when it is one of these or shorter than {@link #MIN_CLAIM_WORDS}
     * words; any other heading still states a fact and needs a citation ("### Grafana is used for alerts").
     */
    static final Set<String> SECTION_LABELS = Set.of(
            "purpose", "architecture", "main components", "components", "tech stack", "technology stack",
            "how to run", "how to run it", "running locally", "what it does here", "why it is needed",
            "summary", "overview", "steps", "flow", "details", "configuration", "location", "where it is",
            "example", "code", "snippet", "notes", "key files", "endpoints", "services", "dependencies",
            "kya karta hai", "kyu zaroori hai", "kahan use hota hai");

    static boolean isLabel(String text) {
        String withoutMarkers = CitationExtractor.MARKER_RUN.matcher(text).replaceAll(" ");
        String plain = withoutMarkers.replaceAll("[*_`]", "").replaceAll("[:.]+\\s*$", "").strip()
                .toLowerCase(java.util.Locale.ROOT);
        if (SECTION_LABELS.contains(plain)) {
            return true;
        }
        Matcher words = WORD.matcher(plain);
        int count = 0;
        while (words.find()) {
            count++;
        }
        return count < MIN_CLAIM_WORDS;
    }

    static boolean isTableRow(String line) {
        String s = line.strip();
        return s.startsWith("|") && s.indexOf('|', 1) > 0;
    }

    static boolean isTableSeparator(String line) {
        return TABLE_SEPARATOR.matcher(line.strip()).matches();
    }

    private List<Claim> claims(String prose, int n) {

        List<Claim> out = new ArrayList<>();
        String[] lines = prose.split("\\R");

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.strip();

            // Tables: the separator and the header row (the row right above a separator) are labels; every body
            // row is one claim that must carry its own citation.
            if (isTableRow(trimmed)) {
                if (isTableSeparator(trimmed)) {
                    continue;
                }
                if (i + 1 < lines.length && isTableSeparator(lines[i + 1])) {
                    continue;
                }
                out.add(new Claim(trimmed.replace('|', ' ').strip(), new LinkedHashSet<>(citations.extract(trimmed, n))));
                continue;
            }

            // Headings and bold-only lines that are labels state nothing; any other heading is checked as prose.
            Matcher heading = HEADING.matcher(trimmed);
            if (heading.matches() && isLabel(heading.group(1))) {
                continue;
            }
            Matcher bold = BOLD_ONLY.matcher(trimmed);
            if (bold.matches() && (isLabel(bold.group(1)) || trimmed.endsWith(":") || bold.group(1).strip().endsWith(":"))) {
                continue;
            }

            String stripped = LIST_OR_HEADING_PREFIX.matcher(trimmed).replaceFirst("");

            for (String sentence : SENTENCE_BREAK.split(stripped)) {

                String s = sentence.strip();
                if (s.isEmpty()) {
                    continue;
                }

                List<Integer> ids = citations.extract(s, n);

                // "Claim. [2]" style: a citation-only fragment belongs to the previous claim.
                if (CITATION_ONLY.matcher(s).matches()) {
                    if (!out.isEmpty()) {
                        out.get(out.size() - 1).ids.addAll(ids);
                    }
                    continue;
                }

                if (isClaim(s)) {
                    out.add(new Claim(s, new LinkedHashSet<>(ids)));
                }
            }
        }

        return out;
    }

    private static boolean isClaim(String sentence) {

        String withoutMarkers = CitationExtractor.MARKER_RUN.matcher(sentence).replaceAll(" ").strip();

        // "**Lead-in:**" / "*Lead-in:*" are lead-ins too: ignore closing emphasis when looking for the colon.
        if (TRAILING_EMPHASIS.matcher(withoutMarkers).replaceFirst("").endsWith(":")) {
            return false;
        }

        Matcher words = WORD.matcher(withoutMarkers);
        int count = 0;
        while (words.find()) {
            count++;
        }
        return count >= MIN_CLAIM_WORDS;
    }

    static Set<String> identifiersIn(String sentence) {
        return identifiersIn(sentence, Set.of());
    }

    /** As {@link #identifiersIn(String)}, also ignoring {@code languageNoise} inside code spans. */
    static Set<String> identifiersIn(String sentence, Set<String> languageNoise) {

        Set<String> out = new LinkedHashSet<>();

        for (String span : MarkdownCode.inlineSpans(sentence)) {
            Matcher m = CODE_TOKEN.matcher(span);
            while (m.find()) {
                String token = m.group();
                if (token.length() >= 2 && !CODE_NOISE.contains(token) && !languageNoise.contains(token)) {
                    out.add(token);
                }
            }
        }

        Matcher m = PROSE_IDENTIFIER.matcher(MarkdownCode.withoutCode(sentence));
        while (m.find()) {
            out.add(m.group());
        }

        return out;
    }

    private static Set<Integer> allIds(int n) {
        Set<Integer> ids = new LinkedHashSet<>();
        for (int i = 1; i <= n; i++) {
            ids.add(i);
        }
        return ids;
    }

    /** The keywords of the languages the cited excerpts are written in (by file extension); none for Java. */
    static Set<String> languageNoise(List<ScoredChunk> included, Set<Integer> ids) {
        Set<String> noise = new java.util.HashSet<>();
        for (int id : ids) {
            String path = included.get(id - 1).chunk().filePath();
            String lower = path == null ? "" : path.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".py")) {
                noise.addAll(PYTHON_NOISE);
            } else if (lower.endsWith(".go")) {
                noise.addAll(GO_NOISE);
            } else if (lower.matches(".*\\.(?:js|jsx|mjs|cjs|ts|tsx)")) {
                noise.addAll(SCRIPT_NOISE);
            }
        }
        return noise;
    }

    private static String evidenceText(List<ScoredChunk> included, Set<Integer> ids) {

        StringBuilder sb = new StringBuilder();
        for (int id : ids) {
            RetrievedChunk c = included.get(id - 1).chunk();
            sb.append(c.content() == null ? "" : c.content()).append('\n')
                    .append(c.symbolName() == null ? "" : c.symbolName()).append('\n')
                    .append(c.filePath() == null ? "" : c.filePath()).append('\n');
        }
        return sb.toString();
    }

    /** Whole-word presence; dotted names are also accepted when every segment is present. */
    static boolean mentions(String evidence, String identifier) {

        String id = identifier.endsWith("()") ? identifier.substring(0, identifier.length() - 2) : identifier;

        if (containsWord(evidence, id) || containsWord(evidence.toLowerCase(Locale.ROOT), id.toLowerCase(Locale.ROOT))) {
            return true;
        }

        if (id.contains(".")) {
            for (String segment : id.split("\\.")) {
                if (!segment.isEmpty() && !containsWord(evidence, segment)) {
                    return false;
                }
            }
            return true;
        }

        return false;
    }

    private static boolean containsWord(String haystack, String word) {
        return Pattern.compile("(?<![\\w$])" + Pattern.quote(word) + "(?![\\w$])").matcher(haystack).find();
    }

    private static boolean fencedCodeIsSupported(String answer, List<ScoredChunk> included) {

        List<String> bodies = MarkdownCode.fencedBodies(answer);
        if (bodies.isEmpty()) {
            return true;
        }

        List<String> sources = new ArrayList<>();
        for (ScoredChunk sc : included) {
            sources.add(normalise(sc.chunk().content() == null ? "" : sc.chunk().content()));
        }

        for (String body : bodies) {
            for (String line : body.split("\\R")) {
                String l = normalise(line);
                if (isTrivialCodeLine(l)) {
                    continue;
                }
                boolean found = false;
                for (String src : sources) {
                    if (src.contains(l)) {
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    return false;
                }
            }
        }

        return true;
    }

    private static boolean isTrivialCodeLine(String l) {
        return l.isEmpty()
                || l.matches("[{}()\\[\\];,.]*")
                || l.matches("(\\.\\.\\.|…)+;?")
                || l.startsWith("//")
                || l.startsWith("/*")
                || l.startsWith("*")
                || l.startsWith("#");
    }

    private static String normalise(String s) {
        return s.replaceAll("\\s+", " ").strip();
    }
}
