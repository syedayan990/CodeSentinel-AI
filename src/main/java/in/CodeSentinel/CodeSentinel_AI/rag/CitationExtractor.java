
package in.CodeSentinel.CodeSentinel_AI.rag;

import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class CitationExtractor {

    private static final Pattern REF =
            Pattern.compile("\\[(\\d+(?:\\s*,\\s*\\d+)*)]");

    /**
     * Returns valid excerpt numbers (1.maxId)
     * in order of first appearance.
     */
    public List<Integer> extract(String answer, int maxId) {

        Set<Integer> ids = new LinkedHashSet<>();

        if (answer == null || maxId < 1) {
            return List.of();
        }

        Matcher matcher = REF.matcher(answer);

        while (matcher.find()) {

            for (String part : matcher.group(1).split(",")) {

                try {
                    int id = Integer.parseInt(part.trim());

                    if (id >= 1 && id <= maxId) {
                        ids.add(id);
                    }

                } catch (NumberFormatException ignored) {
                    // Too large to be a valid excerpt number.
                }
            }
        }

        return List.copyOf(ids);
    }
}
