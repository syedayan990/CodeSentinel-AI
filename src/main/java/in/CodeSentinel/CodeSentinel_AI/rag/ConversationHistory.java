package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.guard.InputGuard;
import in.CodeSentinel.CodeSentinel_AI.guard.TaintTracker;
import in.CodeSentinel.CodeSentinel_AI.rag.api.ChatRequest;
import in.CodeSentinel.CodeSentinel_AI.rag.api.HistoryTurn;

import java.util.ArrayList;
import java.util.List;

/**
 * The client-sent previous turns of a follow-up question (answer-policy fix, issue 8), checked and cleaned. Nothing
 * is stored server-side. Everything here is UNTRUSTED:
 * <ul>
 *   <li>every earlier question passes {@link InputGuard#checkQuestion} (a blocked one fails the request with 400
 *       {@code PROMPT_INJECTION_DETECTED}, exactly like the current question);</li>
 *   <li>earlier answers lose their citation markers ({@code [1]}: they referred to other excerpts and must never be
 *       mistaken for citations of this request's excerpts);</li>
 *   <li>both have invisible text removed and credentials masked ({@link TaintTracker#clean});</li>
 *   <li>at most {@link ChatRequest#MAX_HISTORY} turns (the last ones), each cut to its size limit.</li>
 * </ul>
 * The prompt shows them inside {@code <conversation>} as context for understanding the follow-up only: never
 * evidence, never citable ({@link PromptBuilder}).
 */
public final class ConversationHistory {

    static final int MAX_QUESTION_CHARS = 2000;
    static final int MAX_ANSWER_CHARS = 4000;

    public static final ConversationHistory EMPTY = new ConversationHistory(List.of());

    /** One cleaned turn. */
    public record Turn(String question, String answer) {
    }

    private final List<Turn> turns;

    private ConversationHistory(List<Turn> turns) {
        this.turns = List.copyOf(turns);
    }

    /**
     * Checks and cleans the client's turns.
     *
     * @throws in.CodeSentinel.CodeSentinel_AI.common.ApiException 400 when an earlier question is blocked by the
     *                                                              input guard
     */
    public static ConversationHistory of(List<HistoryTurn> raw) {
        if (raw == null || raw.isEmpty()) {
            return EMPTY;
        }
        List<HistoryTurn> last = raw.size() > ChatRequest.MAX_HISTORY
                ? raw.subList(raw.size() - ChatRequest.MAX_HISTORY, raw.size()) : raw;
        List<Turn> out = new ArrayList<>(last.size());
        for (HistoryTurn t : last) {
            if (t == null || t.question() == null || t.question().isBlank()) {
                continue;
            }
            InputGuard.checkQuestion(t.question());
            String q = cut(TaintTracker.clean(t.question()).text(), MAX_QUESTION_CHARS);
            String a = t.answer() == null ? "" : cut(TaintTracker.clean(withoutCitations(t.answer())).text(),
                    MAX_ANSWER_CHARS);
            out.add(new Turn(q.strip(), a.strip()));
        }
        return out.isEmpty() ? EMPTY : new ConversationHistory(out);
    }

    /** Citation markers removed from prose (code is left as it is). */
    static String withoutCitations(String answer) {
        return MarkdownCode.mapProse(answer, prose -> CitationExtractor.MARKER_RUN.matcher(prose).replaceAll(""));
    }

    private static String cut(String s, int max) {
        if (s == null) {
            return "";
        }
        if (s.length() <= max) {
            return s;
        }
        int end = max;
        if (Character.isHighSurrogate(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end);
    }

    public boolean isEmpty() {
        return turns.isEmpty();
    }

    public List<Turn> turns() {
        return turns;
    }

    public int size() {
        return turns.size();
    }

    /** The most recent earlier question, or null. */
    public String lastQuestion() {
        return turns.isEmpty() ? null : turns.get(turns.size() - 1).question();
    }

    /** All earlier questions, one per line (the user's own words, for the gap-line identifier check). */
    String questionsText() {
        StringBuilder sb = new StringBuilder();
        for (Turn t : turns) {
            sb.append(t.question()).append('\n');
        }
        return sb.toString();
    }
}
