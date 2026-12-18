package in.CodeSentinel.CodeSentinel_AI;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Startup smoke check for the OpenAI embedding API.
 * Disabled by default; enable with --codesentinel.openai.smoke-test=true
 */
@Component
@ConditionalOnProperty(name = "codesentinel.openai.smoke-test", havingValue = "true")
class OpenAiEmbeddingSmokeTest implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(OpenAiEmbeddingSmokeTest.class);
    private static final int EXPECTED_DIMENSIONS = 1536;

    private final EmbeddingModel embeddingModel;

    OpenAiEmbeddingSmokeTest(EmbeddingModel embeddingModel) {
        this.embeddingModel = embeddingModel;
    }

    @Override
    public void run(ApplicationArguments args) {
        float[] embedding = embeddingModel.embed("CodeSentinel AI repository indexing test");

        if (embedding == null) {
            throw new IllegalStateException("OpenAI embedding returned null");
        }
        if (embedding.length != EXPECTED_DIMENSIONS) {
            throw new IllegalStateException("Expected " + EXPECTED_DIMENSIONS
                    + " embedding dimensions but got " + embedding.length);
        }

        log.info("OpenAI Embedding API working successfully.");
        log.info("Embedding dimensions: {}", embedding.length);
    }
}
