package io.github.syedayan990.codesentinel.rag.api;

import io.github.syedayan990.codesentinel.rag.RagService;
import io.github.syedayan990.codesentinel.rag.RagStreamService;
import io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimiter;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;

/**
 * {@code POST /api/chat/stream}: the same RAG answer as {@code POST /api/chat},
 * delivered as Server-Sent Events ({@code meta}, {@code token}*, then {@code done}
 * or {@code error}).
 *
 * <p>Authentication, validation, rate limiting and the whole preparation stage
 * (ownership check, embedding, retrieval, prompt) run before the response is
 * committed, so their failures are ordinary HTTP errors (400/401/404/409/429/502)
 * rendered by GlobalExceptionHandler. Only failures after that become an
 * {@code error} event.
 *
 * <p>Transport-level endings of an open stream (client disconnect, servlet async
 * timeout) are re-dispatched by Spring MVC as exceptions. They are handled here,
 * ahead of GlobalExceptionHandler's catch-all, because the SSE response is already
 * committed and the stream has already been stopped through {@link SseEmitterSink#bind}.
 */
@RestController
@RequestMapping("/api")
public class ChatStreamController {

    private static final Logger log = LoggerFactory.getLogger(ChatStreamController.class);

    private final RagService ragService;
    private final RagStreamService streamService;
    private final ChatRateLimiter rateLimiter;

    public ChatStreamController(RagService ragService, RagStreamService streamService, ChatRateLimiter rateLimiter) {
        this.ragService = ragService;
        this.streamService = streamService;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping("/chat/stream")
    public ResponseEntity<SseEmitter> stream(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody ChatRequest request
    ) {
        // Identity comes only from the verified JWT, never from the request body.
        long userId = ChatController.userIdFrom(jwt);

        // One acquire per request, before any repository lookup or paid call.
        rateLimiter.acquire(userId);

        // Only the admission checks run before the response starts, so their HTTP errors are unchanged
        // (400 injection / validation, 404 repository, 409 not indexed; 429 rate limit above). Query rewrite,
        // embedding, retrieval, the not-found gate and the prompt run after it, with status events; their failures
        // arrive as the error event, with the same code and message as before.
        RagService.Admission admission = request.imageText() == null
                ? ragService.admitStream(userId, request.repoId(), request.question(), request.history())
                : ragService.admitStream(userId, request.repoId(), request.question(), request.history(),
                        request.imageText());

        SseEmitter emitter = new SseEmitter(streamService.transportTimeoutMillis(admission));
        SseEmitterSink sink = new SseEmitterSink(emitter);
        RagStreamService.Handle handle = streamService.start(admission, sink);
        sink.bind(handle);

        // Never cached, never buffered by a proxy (the response is never compressed: see
        // SseTransportTest, which checks that server.compression cannot apply to text/event-stream).
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-cache, no-store")
                .header("X-Accel-Buffering", "no")
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(emitter);
    }

    /**
     * The client went away while the stream was open (the emitter's onError has already
     * cancelled the stream). Nothing can be written; this is a normal outcome, not a
     * server error. The response parameter marks the request as handled.
     */
    @ExceptionHandler(AsyncRequestNotUsableException.class)
    void clientDisconnected(AsyncRequestNotUsableException ex, HttpServletResponse response) {
        log.debug("Chat stream client disconnected errorType={}", ex.getClass().getSimpleName());
    }

    /**
     * Servlet async timeout: a backstop that fires after the stream's own deadline
     * (the emitter's onTimeout has already ended the stream). The SSE response is
     * committed, so no error body can be rendered.
     */
    @ExceptionHandler(AsyncRequestTimeoutException.class)
    void transportTimedOut(AsyncRequestTimeoutException ex, HttpServletResponse response) {
        log.debug("Chat stream servlet async timeout");
    }

    /** Writes {@link RagStreamEvent}s as SSE frames; JSON payloads via the message converters. */
    static final class SseEmitterSink implements RagStreamService.Sink {

        private final SseEmitter emitter;

        SseEmitterSink(SseEmitter emitter) {
            this.emitter = emitter;
        }

        /** Forwards transport-side termination (disconnect, error, async timeout) to the stream. */
        void bind(RagStreamService.Handle handle) {
            emitter.onCompletion(handle::cancel);
            emitter.onError(e -> handle.cancel());
            emitter.onTimeout(handle::transportTimeout);
        }

        @Override
        public void send(RagStreamEvent event) throws IOException {
            SseEmitter.SseEventBuilder frame = switch (event) {
                case RagStreamEvent.Meta m -> SseEmitter.event().name("meta").data(m, MediaType.APPLICATION_JSON);
                case RagStreamEvent.Status s -> SseEmitter.event().name("status").data(s, MediaType.APPLICATION_JSON);
                case RagStreamEvent.Token t -> SseEmitter.event().name("token").data(t, MediaType.APPLICATION_JSON);
                case RagStreamEvent.Done d -> SseEmitter.event().name("done").data(d, MediaType.APPLICATION_JSON);
                case RagStreamEvent.Failure f -> SseEmitter.event().name("error").data(f, MediaType.APPLICATION_JSON);
                case RagStreamEvent.Heartbeat h -> SseEmitter.event().comment("heartbeat");
            };
            emitter.send(frame);
        }

        @Override
        public void complete() {
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
                // Already completed or the connection is gone.
            }
        }
    }
}
