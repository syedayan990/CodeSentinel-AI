package in.CodeSentinel.CodeSentinel_AI.rag;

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
 *       snake_case, dotted names, calls such as {@code foo()}) appears as a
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

    private final CitationExtractor citations;

    public GroundingVerifier(CitationExtractor citations) {
        this.citations = citations;
    }

    public Outcome verify(String answer, List<ScoredChunk> included) {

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

        for (Claim claim : claims(MarkdownCode.withoutFencedBlocks(answer), n)) {

            if (claim.ids.isEmpty()) {
                return Outcome.UNCITED_CLAIM;
            }

            String evidence = evidenceText(included, claim.ids);
            for (String identifier : identifiersIn(claim.text)) {
                if (!mentions(evidence, identifier)) {
                    return Outcome.UNSUPPORTED_IDENTIFIER;
                }
            }
        }

        return Outcome.GROUNDED;
    }

    // ---- claims ------------------------------------------------------------------------

    private record Claim(String text, Set<Integer> ids) {
    }

    private List<Claim> claims(String prose, int n) {

        List<Claim> out = new ArrayList<>();

        for (String line : prose.split("\\R")) {

            String stripped = LIST_OR_HEADING_PREFIX.matcher(line.strip()).replaceFirst("");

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

    // ---- identifiers ---------------------------------------------------------------------

    static Set<String> identifiersIn(String sentence) {

        Set<String> out = new LinkedHashSet<>();

        for (String span : MarkdownCode.inlineSpans(sentence)) {
            Matcher m = CODE_TOKEN.matcher(span);
            while (m.find()) {
                String token = m.group();
                if (token.length() >= 2 && !CODE_NOISE.contains(token)) {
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

    // ---- fenced code -----------------------------------------------------------------------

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
