
package in.CodeSentinel.CodeSentinel_AI.rag;

import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Component
public class KeywordQueryBuilder {

    static final int MAX_TERMS = 12;

    private static final Pattern IDENTIFIER_TOKEN =
            Pattern.compile("[A-Za-z_$][\\w$]*(?:[.#][A-Za-z_$][\\w$]*)*(?:\\(\\))?");

    /** Also read by {@link QueryTerms} (not-found gate) so both use one stop-word list. */
    static final Set<String> STOP_WORDS = Set.of(
            // English
            "a", "an", "the", "is", "are", "was", "were", "be", "to", "of", "in", "on", "for",
            "and", "or", "what", "how", "why", "where", "which", "who", "does", "do", "did",
            "can", "could", "should", "would", "this", "that", "these", "those", "it", "its",
            "with", "from", "by", "as", "at", "explain", "tell", "me", "about", "please",

            // Common code terms
            "class", "method", "function", "code", "file", "repo", "repository", "project",

            // Hinglish
            "kya", "hai", "hain", "ka", "ki", "ke", "ko", "mein", "se", "kaise", "kahan",
            "kaun", "kon", "kab", "kyun", "aur", "ya", "ye", "yeh", "wo", "woh", "us",
            "karta", "karti", "karte", "kar", "raha", "rahi", "rahe", "hota", "hoti", "hote",
            "batao", "samjhao", "mujhe", "hum", "tum", "apna", "wala", "wali", "wale",

            // Hinglish, added by the AI/RAG answer-policy fix (issue 9): question words, verbs, postpositions
            "kaisa", "kyu", "kaha", "kaunsa", "kaunsi", "ho", "mai", "par", "pe", "isko", "usko",
            "bata", "samjha", "dikhao", "bhi", "sirf"
    );

    /**
     * Builds an OR-style tsquery for the simple config.
     * Example: refund:* | order:*
     * Returns null when the question has no useful terms.
     */
    public String build(String question) {
        if (question == null) {
            return null;
        }

        // Parts of code identifiers (requireIndexedRepo -> require, indexed, repo) are
        // kept even when they are stop words: the index stores them the same way.
        Set<String> identifierParts = new HashSet<>();
        Matcher identifier = IDENTIFIER_TOKEN.matcher(question);
        while (identifier.find()) {
            if (QuestionIdentifiers.isCodeShaped(identifier.group())) {
                for (String part : splitTerms(identifier.group())) {
                    identifierParts.add(part);
                }
            }
        }

        Set<String> terms = new LinkedHashSet<>();

        for (String token : splitTerms(question)) {
            if (token.length() < 2
                    || (STOP_WORDS.contains(token) && !identifierParts.contains(token))) {
                continue;
            }

            terms.add(token);

            if (terms.size() == MAX_TERMS) {
                break;
            }
        }

        if (terms.isEmpty()) {
            return null;
        }

        return terms.stream()
                .map(t -> t.length() >= 4 ? t + ":*" : t)
                .collect(Collectors.joining(" | "));
    }

    /** CamelCase split + lower-case + split on non-alphanumerics (same as the index side). */
    private static String[] splitTerms(String text) {
        return text.replaceAll("([a-z0-9])([A-Z])", "$1 $2")
                .toLowerCase(Locale.ROOT)
                .split("[^a-z0-9]+");
    }
}
