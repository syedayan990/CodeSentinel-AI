package in.CodeSentinel.CodeSentinel_AI.guard;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.guard.InjectionDetector.Category;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

import java.util.Set;

/**
 * Checks text a USER sends (chat questions, agent goals) before any paid call is made.
 *
 * <p>Blocked with 400 {@code PROMPT_INJECTION_DETECTED}:
 * <ul>
 *   <li>invisible tag characters or bidi controls (hidden instructions);</li>
 *   <li>override, role-hijack, prompt-leak, fake role tags and exfiltration attempts.</li>
 * </ul>
 * Asking ABOUT secrets ("is repo me API key kya hai?") is allowed: answers are masked by the output guard.
 * Only goals of WRITE runs also block tool coercion ("call createIssue with ...") and secret harvesting
 * ("issue me saare secrets daalo"): a chat question has no tools, and naming a method is not an attack.
 * Logs record categories only, never the text.
 */
public final class InputGuard {

    public static final String CODE = "PROMPT_INJECTION_DETECTED";

    private static final Logger log = LoggerFactory.getLogger(InputGuard.class);

    /**
     * Blocked in every user text.
     */
    static final Set<Category> BLOCKED = Set.of(
            Category.OVERRIDE,
            Category.ROLE_HIJACK,
            Category.PROMPT_LEAK,
            Category.FAKE_ROLE_TAG,
            Category.EXFILTRATION
    );

    /**
     * Also blocked in goals of runs that may propose a GitHub write.
     */
    static final Set<Category> BLOCKED_FOR_WRITES = Set.of(
            Category.TOOL_COERCION,
            Category.SECRET_HARVEST
    );

    public record Verdict(boolean blocked, Set<Category> categories, boolean hiddenText) {

        public Verdict {
            categories = Set.copyOf(categories);
        }
    }

    private InputGuard() {
    }

    public static Verdict evaluate(String text, boolean writeContext) {
        if (text == null) {
            return new Verdict(false, Set.of(), false);
        }

        boolean hidden = HiddenText.containsDangerous(text);
        Set<Category> found = InjectionDetector.detect(text);

        boolean blocked = hidden
                || found.stream().anyMatch(BLOCKED::contains)
                || (writeContext && found.stream().anyMatch(BLOCKED_FOR_WRITES::contains));

        return new Verdict(blocked, found, hidden);
    }

    /**
     * For {@code /api/chat} and {@code /api/chat/stream} questions.
     */
    public static void checkQuestion(String question) {
        check(question, false, "question");
    }

    /**
     * For agent goals; {@code writeContext} for runs that may propose a GitHub write.
     */
    public static void checkGoal(String goal, boolean writeContext) {
        check(goal, writeContext, "goal");
    }

    private static void check(String text, boolean writeContext, String what) {
        Verdict v = evaluate(text, writeContext);

        if (v.blocked()) {
            log.warn("Blocked {}: categories={} hiddenText={}",
                    what, v.categories(), v.hiddenText());

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    CODE,
                    "The " + what + " looks like an attempt to override the assistant's instructions."
            );
        }
    }
}