
package in.CodeSentinel.CodeSentinel_AI.repos;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record ConnectRepoRequest(

        @NotBlank(message = "Repository name is required")

        @Pattern(
                regexp = "^[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}$",
                message = "fullName must look like owner/repo"
        )

        String fullName

) {
}
