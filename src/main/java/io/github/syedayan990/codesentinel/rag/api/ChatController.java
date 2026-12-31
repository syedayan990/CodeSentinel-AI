
package io.github.syedayan990.codesentinel.rag.api;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.rag.RagService;
import io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimiter;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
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
        long userId = userIdFrom(jwt);

        // Throttle before any repository lookup or paid embedding/LLM call.
        rateLimiter.acquire(userId);

        // The client's earlier turns of this thread (empty for a first question); never stored.
        if (request.imageText() == null) {
            return ragService.ask(
                    userId,
                    request.repoId(),
                    request.question(),
                    request.history()
            );
        }
        return ragService.ask(userId, request.repoId(), request.question(), request.history(), request.imageText());
    }

    /**
     * Our tokens carry the numeric user id as subject. Anything else (missing,
     * non-numeric, non-positive) is rejected as 401 rather than surfacing as a 500.
     */
    static long userIdFrom(Jwt jwt) {
        String subject = jwt == null ? null : jwt.getSubject();
        try {
            long id = Long.parseLong(subject);
            if (id > 0) {
                return id;
            }
        } catch (NumberFormatException ignored) {
            // fall through
        }
        throw new ApiException(
                HttpStatus.UNAUTHORIZED,
                "INVALID_TOKEN",
                "Authentication token is invalid."
        );
    }
}
