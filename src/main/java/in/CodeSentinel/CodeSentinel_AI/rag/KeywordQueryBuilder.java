
package in.CodeSentinel.CodeSentinel_AI.rag;

import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class KeywordQueryBuilder {

    static final int MAX_TERMS = 12;

    private static final Set<String> STOP_WORDS = Set.of(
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
            "batao", "samjhao", "mujhe", "hum", "tum", "apna", "wala", "wali", "wale"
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

        String split = question.replaceAll("([a-z0-9])([A-Z])", "$1 $2");

        Set<String> terms = new LinkedHashSet<>();

        for (String token : split.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (token.length() < 2 || STOP_WORDS.contains(token)) {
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
}
