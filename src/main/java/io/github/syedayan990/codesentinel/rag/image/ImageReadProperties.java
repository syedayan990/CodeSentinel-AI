package io.github.syedayan990.codesentinel.rag.image;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Reading an image into the question box ({@code codesentinel.multimodal.image.*}). Off by default.
 *
 * @param maxImageTokens the tokens reserved for the image itself; the provider bills images by size, not by bytes
 */
@ConfigurationProperties(prefix = "codesentinel.multimodal.image")
public record ImageReadProperties(Boolean enabled, String model, Integer maxImageTokens, Integer maxCompletionTokens,
                                  String reasoningEffort) {

    public ImageReadProperties {
        enabled = enabled != null && enabled;
        maxImageTokens = maxImageTokens == null ? 4000 : maxImageTokens;
        maxCompletionTokens = maxCompletionTokens == null ? 1500 : maxCompletionTokens;
        if (maxImageTokens < 1 || maxCompletionTokens < 1) {
            throw new IllegalArgumentException(
                    "codesentinel.multimodal.image.max-image-tokens and max-completion-tokens must be positive.");
        }
    }
}
