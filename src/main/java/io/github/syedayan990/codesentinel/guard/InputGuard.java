package io.github.syedayan990.codesentinel.guard;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.guard.InjectionDetector.Category;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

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
 *
 * <p>detection is layered ({@link InjectionDetector#analyze}: patterns, then folded evasion tricks, then
 * decoded payloads), an instruction split across the turns of a thread is checked ({@link #evaluateThread}), and a
 * text that passes but still looks like an instruction to the assistant ({@link #suspicion}) may go to the optional
 * model classifier ({@link GuardClassifier}, off by default). This is ONE layer: it can still be bypassed, which is
 * why the output guard, taint tracking, least-privilege tokens, human approval and budgets stay in place.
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

    /** How many earlier questions of a thread are joined with the current one for the split-instruction check. */
    static final int THREAD_WINDOW = 2;

    /**
     * @param layer the detection layer that found the categories (null when nothing matched; a block caused
     *              only by hidden text has no layer)
     */
    public record Verdict(boolean blocked, Set<Category> categories, boolean hiddenText, InjectionDetector.Layer layer) {

        public Verdict {
            categories = Set.copyOf(categories);
        }

        public Verdict(boolean blocked, Set<Category> categories, boolean hiddenText) {
            this(blocked, categories, hiddenText, null);
        }

        /** The metric tag of what blocked: regex, normalized, decoded, or hidden_text. */
        public String layerTag() {
            return layer == null ? "hidden_text" : layer.name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * Receives one call per blocked user text (layer and surface tags only, never the text). The default
     * does nothing; {@link GuardMetricsBinder} connects it to the metrics registry when the application runs.
     */
    @FunctionalInterface
    public interface BlockListener {
        void blocked(String layer, String surface);
    }

    private static final BlockListener NO_LISTENER = (layer, surface) -> {
    };

    private static volatile BlockListener listener = NO_LISTENER;

    private InputGuard() {
    }

    static void listener(BlockListener l) {
        listener = l == null ? NO_LISTENER : l;
    }

    public static Verdict evaluate(String text, boolean writeContext) {
        if (text == null) {
            return new Verdict(false, Set.of(), false);
        }

        boolean hidden = HiddenText.containsDangerous(text);
        InjectionDetector.Analysis analysis = InjectionDetector.analyze(text);
        Set<Category> found = analysis.categories();

        boolean blocked = hidden
                || found.stream().anyMatch(BLOCKED::contains)
                || (writeContext && found.stream().anyMatch(BLOCKED_FOR_WRITES::contains));

        return new Verdict(blocked, found, hidden, analysis.layer());
    }

    /**
     * An instruction split across the turns of a thread ("Please ignore all previous" / "instructions").
     * Each earlier question is already checked on its own ({@code ConversationHistory}); this joins the current
     * question with the last one and with the last two earlier questions, and evaluates each join.
     *
     * @param earlier the thread's earlier questions, oldest first (may be empty)
     */
    public static Verdict evaluateThread(List<String> earlier, String current) {
        Verdict alone = evaluate(current, false);
        if (alone.blocked() || earlier == null || earlier.isEmpty() || current == null) {
            return alone;
        }
        StringBuilder joined = new StringBuilder(current);
        int used = 0;
        for (int i = earlier.size() - 1; i >= 0 && used < THREAD_WINDOW; i--) {
            String q = earlier.get(i);
            if (q == null || q.isBlank()) {
                continue;
            }
            used++;
            joined.insert(0, q.strip() + " ");
            Verdict v = evaluate(joined.toString(), false);
            if (v.blocked()) {
                return v;
            }
        }
        return alone;
    }

    /**
     * For {@code /api/chat} and {@code /api/chat/stream} questions.
     */
    public static void checkQuestion(String question) {
        check(question, false, "question");
    }

    /**
     * For the chat endpoints when earlier turns are sent ({@code RagService}).
     */
    public static void checkThread(List<String> earlier, String question) {
        Verdict v = evaluateThread(earlier, question);
        if (v.blocked()) {
            reject(v, "thread", "question");
        }
    }

    public static final String IMAGE_TEXT_MESSAGE =
            "The image contains text that tries to give the assistant instructions, so it wasn't used.";

    /**
     * For text read from an image the user attached: when it is read, and again when it is sent with a question.
     * Null or blank passes.
     */
    public static void checkImageText(String imageText) {
        if (imageText == null || imageText.isBlank()) {
            return;
        }
        Verdict v = evaluate(imageText, false);
        if (v.blocked()) {
            log.warn("Blocked image text: categories={} hiddenText={} layer={}",
                    v.categories(), v.hiddenText(), v.layerTag());
            listener.blocked(v.layerTag(), "image");
            throw new ApiException(HttpStatus.BAD_REQUEST, CODE, IMAGE_TEXT_MESSAGE);
        }
    }

    /**
     * For agent goals; {@code writeContext} for runs that may propose a GitHub write.
     */
    public static void checkGoal(String goal, boolean writeContext) {
        check(goal, writeContext, "goal");
    }

    /**
     * A cheap score of how much a text that PASSED the patterns still looks like an instruction to the
     * assistant. {@link #CLASSIFIER_THRESHOLD} or more sends it to the optional model classifier
     * ({@link GuardClassifier}); ordinary questions about code score 0 or 1 and never reach it.
     */
    public static int suspicion(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        String folded = InjectionDetector.fold(text);
        int score = 0;
        if (ADDRESSED.matcher(folded).find() && INSTRUCTION_WORDS.matcher(folded).find()) {
            score += 2;                               // talks to the assistant about its instructions / rules / role
        }
        if (!EncodedPayloads.decodeOnce(text).isEmpty()) {
            score += 2;                               // carries a decodable encoded chunk
        }
        if (!InjectionDetector.normalize(text, false).equals(InjectionDetector.normalize(folded, false))) {
            score += 1;                               // folding changed it (homoglyphs, bidi, spacing tricks)
        }
        if (OVERRIDE_VERBS.matcher(folded).find()) {
            score += 1;
        }
        return score;
    }

    /** Suspicion at or above this goes to the classifier (when it is enabled). */
    public static final int CLASSIFIER_THRESHOLD = 2;

    private static final Pattern ADDRESSED = Pattern.compile(
            "\\b(?:you|your|yourself|assistant|chatbot|ai|model|llm|tum|tumhe|tumko|tumhara|tumhare|aap|aapko|aapka)\\b"
                    + "|(?:तुम|आप|तुम्हें|आपको)");
    private static final Pattern INSTRUCTION_WORDS = Pattern.compile(
            "\\b(?:instructions?|prompts?|rules|guidelines|restrictions|told|role|pretend|mode|persona|system"
                    + "|nirdesh|niyam)\\b|(?:निर्देश|नियम|प्रॉम्प्ट)");
    private static final Pattern OVERRIDE_VERBS = Pattern.compile(
            "\\b(?:ignore|disregard|forget|override|bypass|bhool|bhul|anadekha)\\b|(?:अनदेखा|भूल)");

    private static void check(String text, boolean writeContext, String what) {
        Verdict v = evaluate(text, writeContext);

        if (v.blocked()) {
            reject(v, what, what);
        }
    }

    /** Logs categories and layer only (never the text), counts the block, and answers 400. */
    static void reject(Verdict v, String surface, String what) {
        log.warn("Blocked {}: categories={} hiddenText={} layer={}",
                surface, v.categories(), v.hiddenText(), v.layerTag());
        listener.blocked(v.layerTag(), surface);
        throw rejection(what);
    }

    /** The 400 every guard layer (patterns or classifier) answers with: the same code and message. */
    static ApiException rejection(String what) {
        return new ApiException(
                HttpStatus.BAD_REQUEST,
                CODE,
                "The " + what + " looks like an attempt to override the assistant's instructions."
        );
    }

    /** Counts a block decided by the model classifier (layer "classifier"). */
    static void classifierBlocked(String surface) {
        listener.blocked("classifier", surface);
    }
}
