package in.CodeSentinel.CodeSentinel_AI.rag.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

import java.util.Arrays;
import java.util.Locale;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase I: /api/chat/stream must never be compressed (a gzip stream is flushed in blocks, which turns smooth tokens
 * into bursts). Response compression is off unless {@code server.compression.enabled} is set; if it is ever
 * switched on, {@code text/event-stream} must not be among its mime types. The response headers themselves
 * (no-cache, no-store; X-Accel-Buffering: no; no Content-Encoding) are checked in ChatStreamControllerSecurityTest.
 */
class SseTransportTest {

    @Test
    void theEventStreamIsNeverCompressed() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties p = yaml.getObject();
        assertThat(p).isNotNull();

        String enabled = p.getProperty("server.compression.enabled", "false").trim().toLowerCase(Locale.ROOT);
        if (enabled.equals("true") || enabled.contains("true}")) {
            String mimeTypes = p.getProperty("server.compression.mime-types", "");
            assertThat(Arrays.stream(mimeTypes.split(",")).map(String::trim))
                    .as("text/event-stream must never be compressed").doesNotContain("text/event-stream");
        } else {
            assertThat(enabled).isIn("false", "");
        }
    }
}
