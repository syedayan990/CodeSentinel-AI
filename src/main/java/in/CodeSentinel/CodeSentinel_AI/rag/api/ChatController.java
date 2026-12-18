
package in.CodeSentinel.CodeSentinel_AI.rag.api;

import in.CodeSentinel.CodeSentinel_AI.rag.RagService;

import jakarta.validation.Valid;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class ChatController {

    private final RagService ragService;

    public ChatController(RagService ragService) {
        this.ragService = ragService;
    }

    @PostMapping("/chat")
    public ChatAnswer chat(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody ChatRequest request
    ) {
        return ragService.ask(
                Long.valueOf(jwt.getSubject()),
                request.repoId(),
                request.question()
        );
    }
}
