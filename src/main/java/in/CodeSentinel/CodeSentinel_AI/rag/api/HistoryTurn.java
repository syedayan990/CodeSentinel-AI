package in.CodeSentinel.CodeSentinel_AI.rag.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * One previous turn of the current chat thread, sent by the client with a follow-up question (answer-policy fix,
 * issue 8). Nothing is stored server-side. Both texts are UNTRUSTED: the question is checked by the input guard, the
 * answer has its citation markers stripped and credentials masked, and neither is ever evidence or citable.
 *
 * @param question the earlier question (1 to 2,000 characters, like {@link ChatRequest#question()})
 * @param answer   the answer the client showed for it (at most 4,000 characters; may be empty)
 */
public record HistoryTurn(
        @NotBlank @Size(max = 2000) String question,
        @Size(max = 4000) String answer
) {
}
