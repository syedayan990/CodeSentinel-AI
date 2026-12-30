package io.github.syedayan990.codesentinel.rag;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Binding-time validation of app.rag.stream.* (no Spring context). */
class RagStreamPropertiesTest {

    @Test
    void unsetValuesFallBackToDefaults() {
        RagStreamProperties p = RagStreamProperties.defaults();
        assertEquals(Duration.ofSeconds(30), p.idleTimeout());
        assertEquals(Duration.ofSeconds(120), p.maxDuration());
        assertEquals(Duration.ofSeconds(10), p.heartbeatInterval());
    }

    @Test
    void explicitValuesAreKept() {
        RagStreamProperties p = new RagStreamProperties(
                Duration.ofMillis(100), Duration.ofMillis(500), Duration.ofMillis(50));
        assertEquals(Duration.ofMillis(100), p.idleTimeout());
        assertEquals(Duration.ofMillis(500), p.maxDuration());
        assertEquals(Duration.ofMillis(50), p.heartbeatInterval());
    }

    @Test
    void zeroOrNegativeValuesFailStartup() {
        assertThrows(IllegalArgumentException.class,
                () -> new RagStreamProperties(Duration.ZERO, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> new RagStreamProperties(null, Duration.ofSeconds(-1), null));
        assertThrows(IllegalArgumentException.class,
                () -> new RagStreamProperties(null, null, Duration.ZERO));
    }

    @Test
    void writerSettingsDefaultAndRejectNonPositiveValues() {
        RagStreamProperties p = RagStreamProperties.defaults();
        assertEquals(16, p.writerThreads());
        assertEquals(1024, p.writerQueueCapacity());
        assertEquals(512, p.streamBufferEvents());

        assertThrows(IllegalArgumentException.class,
                () -> new RagStreamProperties(null, null, null, 0, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> new RagStreamProperties(null, null, null, null, -1, null));
        assertThrows(IllegalArgumentException.class,
                () -> new RagStreamProperties(null, null, null, null, null, 0));
    }

    @Test
    void maxDurationMustExceedIdleTimeout() {
        assertThrows(IllegalArgumentException.class,
                () -> new RagStreamProperties(Duration.ofSeconds(30), Duration.ofSeconds(30), null));
        assertThrows(IllegalArgumentException.class,
                () -> new RagStreamProperties(Duration.ofSeconds(60), Duration.ofSeconds(30), null));
    }
}
