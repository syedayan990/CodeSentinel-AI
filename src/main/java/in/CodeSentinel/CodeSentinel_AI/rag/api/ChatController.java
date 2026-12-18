
package in.CodeSentinel.CodeSentinel_AI.rag.api;

import in.CodeSentinel.CodeSentinel_AI.rag.RagService;
import in.CodeSentinel.CodeSentinel_AI.rag.ratelimit.ChatRateLimiter;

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
    private final ChatRateLimiter rateLimiter;

    public ChatController(RagService ragService, ChatRateLimiter rateLimiter) {
        this.ragService = ragService;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping("/chat")
    public ChatAnswer chat(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody ChatRequest request
    ) {
        // Identity comes only from the verified JWT, never from the request body.
        Long userId = Long.valueOf(jwt.getSubject());

        // Throttle before any repository lookup or paid embedding/LLM call.
        rateLimiter.acquire(userId);

        return ragService.ask(
                userId,
                request.repoId(),
                request.question()
        );
    }
}
