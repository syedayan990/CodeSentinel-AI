package in.CodeSentinel.CodeSentinel_AI.optimize;

import in.CodeSentinel.CodeSentinel_AI.rag.QuestionIdentifiers;
import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Decides how a chat question is answered in Part 10.
 * <p>
 * Routes pure symbol-location questions to the symbol index
 * and selects a cheap or smart model for questions requiring an LLM.
 * <p>
 * All routing decisions are deterministic and local.
 */
@Component
public class ModelRouter {

    public enum Tier {
        CHEAP,
        SMART
    }

    /**
     * Model selected for a question.
     * A null model means use the application's configured default.
     */
    public record ModelChoice(Tier tier, String model, String reason) {
    }

    /**
     * A symbol named in a pure location question.
     */
    public record SymbolTarget(String name, String owner) {
    }

    private static final String IDENT =
            "`?([A-Za-z_$][\\w$]*(?:[.#][A-Za-z_$][\\w$]*)?)(?:\\(\\))?`?";

    private static final String KIND =
            "(?:class|interface|enum|record|method|function|type|file)";

    /**
     * Matches complete location questions only.
     * Group 1 contains the requested identifier.
     */
    private static final List<Pattern> LOCATION_QUESTIONS = List.of(

            // English: where is X, where can I find X?
            Pattern.compile(
                    "^(?:where\\s+is|where's|where\\s+can\\s+i\\s+find|where\\s+do\\s+i\\s+find|find|locate"
                            + "|location\\s+of)\\s+(?:the\\s+)?(?:"
                            + KIND + "\\s+)?"
                            + IDENT
                            + "(?:\\s+" + KIND + ")?"
                            + "(?:\\s+(?:defined|declared|located|implemented|written))?$"
            ),

            // Which file contains or defines X?
            Pattern.compile(
                    "^(?:which|what)\\s+file\\s+(?:has|contains|defines|declares|holds)\\s+(?:the\\s+)?(?:"
                            + KIND + "\\s+)?"
                            + IDENT
                            + "(?:\\s+" + KIND + ")?$"
            ),

            // Hinglish: X kahan hai? / X class kahan defined hai?
            Pattern.compile(
                    "^(?:" + KIND + "\\s+)?"
                            + IDENT
                            + "(?:\\s+" + KIND + ")?"
                            + "\\s+(?:kahan|kahaan|kaha|kidhar)"
                            + "(?:\\s+(?:defined|define|declared|likha|likhi))?"
                            + "\\s+(?:hai|he|h|hain)$"
            ),

            // Hinglish: X kis file mein hai?
            Pattern.compile(
                    "^(?:" + KIND + "\\s+)?"
                            + IDENT
                            + "(?:\\s+" + KIND + ")?"
                            + "\\s+kis\\s+file\\s+(?:me|mein|mai)"
                            + "(?:\\s+(?:defined|define|likha))?"
                            + "\\s+(?:hai|he|h)$"
            )
    );

    private static final Pattern SPACES =
            Pattern.compile("\\s+");

    private static final Pattern EDGE =
            Pattern.compile("^[\\s\"']+|[\\s\"'?.!]+$");

    /**
     * Words indicating reasoning, a flow, a mechanism or
     * a complex technical question.
     */
    private static final Pattern REASONING = Pattern.compile(
            "\\b(?:why|explain|walk\\s+(?:me\\s+)?through|"
                    + "how\\s+(?:does|do|is|are|can|would|should)\\b|"
                    + "what\\s+happens|kya\\s+hota|kaise|"
                    + "end[- ]to[- ]end|flow|compare|"
                    + "difference|differ|trade-?offs?|design|"
                    + "architecture|security|secure|vulnerab\\w*|"
                    + "exploit|bug|race|thread-?safe|"
                    + "concurren\\w*|deadlock|refactor|improve|"
                    + "should\\s+i|pros\\s+and\\s+cons|"
                    + "kyun|kyon|kyu|samjha\\w*|fark|antar)\\b"
    );

    static final int LONG_QUESTION_CHARS = 180;

    static final int MANY_IDENTIFIERS = 3;

    private final OptimizationProperties props;

    public ModelRouter(OptimizationProperties props) {
        this.props = props;
    }

    /**
     * Detects a pure symbol-location question.
     * <p>
     * Returns empty when the symbol index is disabled,
     * the question is invalid, or the wording asks for more
     * than a simple location.
     */
    public Optional<SymbolTarget> symbolLookup(String question) {

        if (!props.symbolIndexOn()
                || question == null
                || question.isBlank()
                || question.length() > 160) {

            return Optional.empty();
        }

        String normalized = Normalizer.normalize(
                question,
                Normalizer.Form.NFKC
        );

        String q = EDGE.matcher(
                SPACES.matcher(normalized.strip())
                        .replaceAll(" ")
        ).replaceAll("");

        String lower = q.toLowerCase(Locale.ROOT);

        for (Pattern pattern : LOCATION_QUESTIONS) {

            Matcher matcher = pattern.matcher(lower);

            if (matcher.matches()) {

                // Preserve original identifier casing.
                String identifier = q.substring(
                        matcher.start(1),
                        matcher.end(1)
                );

                return Optional.of(target(identifier));
            }
        }

        return Optional.empty();
    }

    /**
     * Converts a qualified identifier into its name and owner.
     * <p>
     * Example:
     * OwnerController.processFindForm
     * <p>
     * name  = processFindForm
     * owner = OwnerController
     */
    static SymbolTarget target(String identifier) {

        String value = identifier.replace('#', '.');

        int dot = value.lastIndexOf('.');

        if (dot < 0) {
            return new SymbolTarget(value, null);
        }

        return new SymbolTarget(
                value.substring(dot + 1),
                value.substring(0, dot)
        );
    }

    /**
     * Selects the cheap or smart model for an LLM question.
     * <p>
     * When routing is disabled, the configured application
     * model is retained.
     */
    public ModelChoice chooseModel(String question) {

        if (!props.modelRoutingOn()) {
            return new ModelChoice(
                    Tier.SMART,
                    null,
                    "routing-off"
            );
        }

        String reason = smartReason(question);

        if (reason == null) {
            return new ModelChoice(
                    Tier.CHEAP,
                    props.router().cheapModel(),
                    "lookup"
            );
        }

        return new ModelChoice(
                Tier.SMART,
                props.router().smartModel(),
                reason
        );
    }

    /**
     * Returns the reason a question requires the smart model.
     * <p>
     * Null means a simple lookup suitable for the cheap model.
     */
    static String smartReason(String question) {

        String q = question == null ? "" : question;

        if (q.length() >= LONG_QUESTION_CHARS) {
            return "long-question";
        }

        if (REASONING.matcher(q.toLowerCase(Locale.ROOT)).find()) {
            return "reasoning";
        }

        if (QuestionIdentifiers.parse(q).symbols().size()
                >= MANY_IDENTIFIERS) {

            return "many-symbols";
        }

        return null;
    }
}