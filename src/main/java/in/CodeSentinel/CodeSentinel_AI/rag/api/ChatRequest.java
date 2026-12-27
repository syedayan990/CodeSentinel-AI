
package in.CodeSentinel.CodeSentinel_AI.rag.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * @param history answer-policy fix issue 8: optional, at most {@link #MAX_HISTORY} previous turns of the current
 *                thread (oldest first), for follow-up questions. Absent or empty for the first question.
 */
public record ChatRequest(
        @NotNull Long repoId,
        @NotBlank
        @Size(min = 3, max = 2000)
        String question,
        @Size(max = MAX_HISTORY)
        List<@NotNull @Valid HistoryTurn> history
) {

    public static final int MAX_HISTORY = 3;

    public ChatRequest {
        history = history == null ? List.of() : history;
    }

    /** Without history (a first question; requests written before issue 8). */
    public ChatRequest(Long repoId, String question) {
        this(repoId, question, List.of());
    }
}
