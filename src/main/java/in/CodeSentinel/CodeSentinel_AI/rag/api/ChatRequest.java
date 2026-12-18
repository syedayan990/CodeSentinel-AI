
package in.CodeSentinel.CodeSentinel_AI.rag.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record ChatRequest(
        @NotNull Long repoId,
        @NotBlank
        @Size(min = 3, max = 2000)
        String question
) {
}
