
package io.github.syedayan990.codesentinel.rag.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * @param history   optional, at most {@link #MAX_HISTORY} previous turns of the current
 *                  thread (oldest first), for follow-up questions. Absent or empty for the first question.
 * @param imageText optional text read from an image the user attached ({@code /api/chat/image-read}). Untrusted
 *                  context for the question, never part of it. Blank becomes null.
 */
public record ChatRequest(
        @NotNull Long repoId,
        @NotBlank
        @Size(min = 3, max = 2000)
        String question,
        @Size(max = MAX_HISTORY)
        List<@NotNull @Valid HistoryTurn> history,
        @Size(max = 2000)
        String imageText
) {

    public static final int MAX_HISTORY = 3;

    public ChatRequest {
        history = history == null ? List.of() : history;
        imageText = imageText == null || imageText.isBlank() ? null : imageText;
    }

    /** Without history (a first question). */
    public ChatRequest(Long repoId, String question) {
        this(repoId, question, List.of());
    }

    /** Without an image. */
    public ChatRequest(Long repoId, String question, List<HistoryTurn> history) {
        this(repoId, question, history, null);
    }
}
