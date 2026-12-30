package io.github.syedayan990.codesentinel.rag;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.time.Duration;

/**
 * Settings for {@code POST /api/chat/stream} ({@code app.rag.stream.*}).
 *
 * <p>Timing:
 * <ul>
 *   <li>{@code idleTimeout}: longest wait for the next chunk from the chat model
 *       (heartbeats do not reset it).</li>
 *   <li>{@code maxDuration}: overall deadline for one streamed answer, measured from
 *       the start of preparation (retrieval time counts against it).</li>
 *   <li>{@code heartbeatInterval}: how often an SSE comment is written while the
 *       stream is open, so proxies keep it alive and disconnected clients are detected.</li>
 * </ul>
 *
 * <p>SSE writing (events are written by a bounded writer pool, never on provider threads):
 * <ul>
 *   <li>{@code writerThreads}: threads shared by all streams for blocking response writes.</li>
 *   <li>{@code writerQueueCapacity}: streams that may wait for a writer thread; a stream
 *       that cannot be scheduled is ended (its provider call is cancelled).</li>
 *   <li>{@code streamBufferEvents}: undelivered events one stream may hold; a client that
 *       falls further behind gets a {@code CLIENT_TOO_SLOW} error and the stream ends.</li>
 * </ul>
 *
 * <p>Unset values fall back to the defaults; explicit invalid values fail
 * application startup instead of being silently replaced.
 */
@ConfigurationProperties(prefix = "app.rag.stream")
public record RagStreamProperties(
        Duration idleTimeout,
        Duration maxDuration,
        Duration heartbeatInterval,
        Integer writerThreads,
        Integer writerQueueCapacity,
        Integer streamBufferEvents
) {

    public static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration DEFAULT_MAX_DURATION = Duration.ofSeconds(120);
    public static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(10);
    public static final int DEFAULT_WRITER_THREADS = 16;
    public static final int DEFAULT_WRITER_QUEUE_CAPACITY = 1024;
    public static final int DEFAULT_STREAM_BUFFER_EVENTS = 512;

    @ConstructorBinding
    public RagStreamProperties {
        if (idleTimeout == null) {
            idleTimeout = DEFAULT_IDLE_TIMEOUT;
        }
        if (maxDuration == null) {
            maxDuration = DEFAULT_MAX_DURATION;
        }
        if (heartbeatInterval == null) {
            heartbeatInterval = DEFAULT_HEARTBEAT_INTERVAL;
        }
        if (writerThreads == null) {
            writerThreads = DEFAULT_WRITER_THREADS;
        }
        if (writerQueueCapacity == null) {
            writerQueueCapacity = DEFAULT_WRITER_QUEUE_CAPACITY;
        }
        if (streamBufferEvents == null) {
            streamBufferEvents = DEFAULT_STREAM_BUFFER_EVENTS;
        }
        requirePositive("app.rag.stream.idle-timeout", idleTimeout);
        requirePositive("app.rag.stream.max-duration", maxDuration);
        requirePositive("app.rag.stream.heartbeat-interval", heartbeatInterval);
        requirePositive("app.rag.stream.writer-threads", writerThreads);
        requirePositive("app.rag.stream.writer-queue-capacity", writerQueueCapacity);
        requirePositive("app.rag.stream.stream-buffer-events", streamBufferEvents);
        if (maxDuration.compareTo(idleTimeout) <= 0) {
            throw new IllegalArgumentException(
                    "app.rag.stream.max-duration must be greater than app.rag.stream.idle-timeout.");
        }
    }

    /** Timing only; writer settings use their defaults. */
    public RagStreamProperties(Duration idleTimeout, Duration maxDuration, Duration heartbeatInterval) {
        this(idleTimeout, maxDuration, heartbeatInterval, null, null, null);
    }

    /** All defaults; used where no configuration binding is available. */
    public static RagStreamProperties defaults() {
        return new RagStreamProperties(null, null, null);
    }

    private static void requirePositive(String name, Duration value) {
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive.");
        }
    }

    private static void requirePositive(String name, int value) {
        if (value < 1) {
            throw new IllegalArgumentException(name + " must be at least 1.");
        }
    }
}
