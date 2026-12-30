package io.github.syedayan990.codesentinel.rag;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RagStreamMetricsTest {

    @Test
    void metersReadTheLiveCountersOfTheStreamService() {
        RagStreamService streams = mock(RagStreamService.class);
        when(streams.activeStreams()).thenReturn(3);
        when(streams.rejectedSchedules()).thenReturn(2);
        when(streams.slowClientFailures()).thenReturn(5);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        new RagStreamMetrics(streams).bindTo(registry);

        assertThat(registry.get("codesentinel.chat.stream.active").gauge().value()).isEqualTo(3.0);
        assertThat(registry.get("codesentinel.chat.stream.rejected").functionCounter().count()).isEqualTo(2.0);
        assertThat(registry.get("codesentinel.chat.stream.client.too.slow").functionCounter().count()).isEqualTo(5.0);
        assertThat(registry.getMeters()).allMatch(m -> m.getId().getTags().isEmpty());
    }
}
