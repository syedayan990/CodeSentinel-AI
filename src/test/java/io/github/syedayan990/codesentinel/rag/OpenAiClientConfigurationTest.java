package io.github.syedayan990.codesentinel.rag;

import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientAsync;
import com.openai.core.ClientOptions;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves that the OpenAI timeout / retry settings in the real application.yml reach
 * the openai-java SDK clients that Spring AI 2.1.0 actually uses, and that no
 * per-request option silently overrides them.
 *
 * <p>Runs only the Spring AI OpenAI auto-configuration with a placeholder API key;
 * the clients are inspected, never called (no network, no cost).
 */
class OpenAiClientConfigurationTest {

    private static List<PropertySource<?>> applicationYml() {
        try {
            return new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml"));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ToolCallingAutoConfiguration.class, OpenAiChatAutoConfiguration.class,
                    OpenAiEmbeddingAutoConfiguration.class))
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withInitializer(ctx -> applicationYml()
                    .forEach(ps -> ctx.getEnvironment().getPropertySources().addLast(ps)))
            // Placeholder only so the client can be constructed; nothing is sent.
            .withPropertyValues("spring.ai.openai.api-key=placeholder-not-a-real-key");

    private static ClientOptions options(Object client) {
        return (ClientOptions) ReflectionTestUtils.getField(client, "clientOptions");
    }

    @Test
    void embeddingClientUses15sPerAttemptAndOneRetry() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            OpenAiEmbeddingModel model = ctx.getBean(OpenAiEmbeddingModel.class);

            ClientOptions client = options(ReflectionTestUtils.getField(model, "openAiClient"));
            assertThat(client.timeout().request()).isEqualTo(Duration.ofSeconds(15));
            assertThat(client.timeout().read()).isEqualTo(Duration.ofSeconds(15));
            assertThat(client.maxRetries()).isEqualTo(1);

            // A non-null per-request timeout would override the client value.
            OpenAiEmbeddingOptions opts = (OpenAiEmbeddingOptions) ReflectionTestUtils.getField(model, "options");
            assertThat(opts.getTimeout()).isIn(null, Duration.ofSeconds(15));

            // Unchanged model settings.
            assertThat(opts.getModel()).isEqualTo("text-embedding-3-small");
            assertThat(opts.getDimensions()).isEqualTo(1536);
        });
    }

    @Test
    void chatClientsUse125sPerAttemptAndOneRetryForBlockingAndStreaming() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            OpenAiChatModel model = ctx.getBean(OpenAiChatModel.class);

            ClientOptions blocking = options(ReflectionTestUtils.getField(model, "openAiClient"));
            ClientOptions streaming = options(ReflectionTestUtils.getField(model, "openAiClientAsync"));
            for (ClientOptions client : List.of(blocking, streaming)) {
                assertThat(client.timeout().request()).isEqualTo(Duration.ofSeconds(125));
                assertThat(client.timeout().read()).isEqualTo(Duration.ofSeconds(125));
                assertThat(client.maxRetries()).isEqualTo(1);
            }

            // A non-null per-request timeout would override the client value.
            OpenAiChatOptions opts = (OpenAiChatOptions) ReflectionTestUtils.getField(model, "options");
            assertThat(opts.getTimeout()).isIn(null, Duration.ofSeconds(125));
            assertThat(opts.getModel()).isEqualTo("gpt-5.4-mini");
        });
    }

    /** SDK cap on each retry backoff, including Retry-After (RetryingHttpClient.MAX_RETRY_DELAY). */
    private static final Duration SDK_MAX_BACKOFF = Duration.ofSeconds(8);

    @Test
    void providerTimeoutsAreOrderedAgainstTheStreamAndMvcDeadlines() {
        runner.run(ctx -> {
            OpenAiChatModel chat = ctx.getBean(OpenAiChatModel.class);
            OpenAiEmbeddingModel embedding = ctx.getBean(OpenAiEmbeddingModel.class);
            Duration chatPerAttempt = options(ReflectionTestUtils.getField(chat, "openAiClientAsync")).timeout().request();
            ClientOptions emb = options(ReflectionTestUtils.getField(embedding, "openAiClient"));
            Duration embeddingWorst = emb.timeout().request().multipliedBy(emb.maxRetries() + 1L)
                    .plus(SDK_MAX_BACKOFF.multipliedBy(emb.maxRetries()));

            RagStreamProperties stream = org.springframework.boot.context.properties.bind.Binder
                    .get(ctx.getEnvironment()).bind("app.rag.stream", RagStreamProperties.class).get();
            Duration mvcAsync = org.springframework.boot.context.properties.bind.Binder
                    .get(ctx.getEnvironment()).bind("spring.mvc.async.request-timeout", Duration.class).get();

            // The application's own stream deadline (a clean STREAM_TIMEOUT that cancels the
            // provider) must fire before the provider call deadline, with the transport grace.
            assertThat(chatPerAttempt).isGreaterThanOrEqualTo(
                    stream.maxDuration().plus(RagStreamService.TRANSPORT_GRACE));
            // ...and the provider deadline must still be bounded by the MVC async timeout.
            assertThat(chatPerAttempt).isLessThan(mvcAsync);
            // Waiting for the question embedding (all attempts + backoff) fits the stream budget.
            assertThat(embeddingWorst).isLessThan(stream.maxDuration());
        });
    }

    @Test
    void sdkClientTypesAreTheOnesInspected() {
        runner.run(ctx -> {
            OpenAiChatModel model = ctx.getBean(OpenAiChatModel.class);
            assertThat(ReflectionTestUtils.getField(model, "openAiClient")).isInstanceOf(OpenAIClient.class);
            assertThat(ReflectionTestUtils.getField(model, "openAiClientAsync")).isInstanceOf(OpenAIClientAsync.class);
        });
    }
}
