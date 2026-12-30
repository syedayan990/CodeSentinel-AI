package io.github.syedayan990.codesentinel.rag;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;

import org.springframework.stereotype.Component;

/**
 * Exposes streaming health as Micrometer meters (picked up automatically by Boot):
 * <ul>
 *   <li>{@code codesentinel.chat.stream.active}: streams still holding a provider call,
 *       timers or pending writes;</li>
 *   <li>{@code codesentinel.chat.stream.rejected}: streams ended because the SSE writer
 *       pool and its queue were full;</li>
 *   <li>{@code codesentinel.chat.stream.client.too.slow}: streams ended because the client
 *       fell more than {@code app.rag.stream.stream-buffer-events} behind.</li>
 * </ul>
 * No user, repository or content data is attached to these meters.
 */
@Component
public class RagStreamMetrics implements MeterBinder {

    private final RagStreamService streams;

    public RagStreamMetrics(RagStreamService streams) {
        this.streams = streams;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder("codesentinel.chat.stream.active", streams, RagStreamService::activeStreams)
                .description("Open chat streams")
                .register(registry);
        FunctionCounter.builder("codesentinel.chat.stream.rejected", streams, s -> s.rejectedSchedules())
                .description("Chat streams ended because no SSE writer could be scheduled")
                .register(registry);
        FunctionCounter.builder("codesentinel.chat.stream.client.too.slow", streams, s -> s.slowClientFailures())
                .description("Chat streams ended because the client could not keep up")
                .register(registry);
    }
}
