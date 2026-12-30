package io.github.syedayan990.codesentinel.guard;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;

/**
 * Model-boundary output guard for the RAG ChatClient.
 *
 * <p>Applies {@link OutputGuard#sanitizeAnswer} to non-streaming answers and
 * {@link OutputGuard.StreamingMasker} to streaming answers.
 *
 * <p>Responsibilities:
 * <ul>
 *   <li>Mask credentials in generated text.</li>
 *   <li>Remove private-key blocks and external images.</li>
 *   <li>Remove responses that repeat internal prompt fingerprints.</li>
 *   <li>Preserve response and generation metadata while replacing text.</li>
 * </ul>
 *
 * <p>The streaming path buffers incomplete segments so credentials split
 * across provider chunks are not released before sanitization.
 *
 * <p>This advisor uses the first generation, consistent with the standard
 * ChatClient content extraction path.
 */
public final class OutputGuardAdvisor implements CallAdvisor, StreamAdvisor {

    private static final Logger log =
            LoggerFactory.getLogger(OutputGuardAdvisor.class);

    @Override
    public String getName() {
        return "CodeSentinelOutputGuard";
    }

    /**
     * Runs before advisors with a higher order value.
     * <p>
     * This allows the output guard to wrap the remaining advisor chain.
     */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 100;
    }

    // ------------------------------------------------------------------
    // Non-streaming call

    @Override
    public ChatClientResponse adviseCall(
            ChatClientRequest request,
            CallAdvisorChain chain
    ) {

        ChatClientResponse response = chain.nextCall(request);

        String text = textOf(response);

        if (text == null) {
            return response;
        }

        String safe = OutputGuard.sanitizeAnswer(text);

        if (safe.equals(text)) {
            return response;
        }

        log.info(
                "Output guard changed a model answer (chars {} -> {})",
                text.length(),
                safe.length()
        );

        return withText(response, safe);
    }

    // ------------------------------------------------------------------
    // Streaming call

    @Override
    public Flux<ChatClientResponse> adviseStream(
            ChatClientRequest request,
            StreamAdvisorChain chain
    ) {

        return Flux.defer(() -> {

            OutputGuard.StreamingMasker masker =
                    new OutputGuard.StreamingMasker();

            ChatClientResponse[] lastResponse =
                    new ChatClientResponse[1];

            Flux<ChatClientResponse> body =
                    chain.nextStream(request)
                            .map(response -> {

                                lastResponse[0] = response;

                                String text = textOf(response);

                                if (text == null) {
                                    return response;
                                }

                                String safeChunk = masker.accept(text);

                                return withText(response, safeChunk);
                            });

            /*
             * Emit any remaining buffered text after the upstream stream
             * completes normally.
             */
            Mono<ChatClientResponse> tail =
                    Mono.defer(() -> {

                        String remaining = masker.finish();

                        if (remaining.isEmpty()) {
                            return Mono.empty();
                        }

                        return Mono.just(
                                createTailResponse(
                                        lastResponse[0],
                                        remaining
                                )
                        );
                    });

            return body.concatWith(tail);
        });
    }

    // ------------------------------------------------------------------
    // Extract model text

    /**
     * Extracts text from the first generation.
     * <p>
     * Returns null when no textual generation is available.
     */
    static String textOf(ChatClientResponse response) {

        if (response == null
                || response.chatResponse() == null
                || response.chatResponse().getResults() == null
                || response.chatResponse().getResults().isEmpty()) {

            return null;
        }

        Generation generation =
                response.chatResponse().getResults().get(0);

        if (generation == null || generation.getOutput() == null) {
            return null;
        }

        return generation.getOutput().getText();
    }

    // ------------------------------------------------------------------
    // Replace response text

    /**
     * Replaces the first generation's text while preserving:
     * - Assistant message properties and tool-call information;
     * - Generation metadata;
     * - ChatResponse metadata;
     * - ChatClientResponse context.
     */
    static ChatClientResponse withText(
            ChatClientResponse response,
            String text
    ) {

        if (response == null
                || response.chatResponse() == null
                || response.chatResponse().getResults() == null
                || response.chatResponse().getResults().isEmpty()) {

            return response;
        }

        ChatResponse original =
                response.chatResponse();

        List<Generation> results =
                new ArrayList<>(original.getResults());

        Generation first =
                results.get(0);

        if (first == null || first.getOutput() == null) {
            return response;
        }

        AssistantMessage safeMessage =
                first.getOutput()
                        .mutate()
                        .content(text)
                        .build();

        Generation safeGeneration =
                new Generation(
                        safeMessage,
                        first.getMetadata()
                );

        results.set(0, safeGeneration);

        ChatResponse replaced =
                new ChatResponse(
                        results,
                        original.getMetadata()
                );

        return response.mutate()
                .chatResponse(replaced)
                .build();
    }

    // ------------------------------------------------------------------
    // Final buffered stream response

    /**
     * Creates the final response for buffered streaming text.
     * <p>
     * Preserves the last available generation metadata,
     * ChatResponse metadata and ChatClientResponse context.
     */
    private static ChatClientResponse createTailResponse(
            ChatClientResponse last,
            String remaining
    ) {

        ChatResponse original =
                last == null ? null : last.chatResponse();

        Generation template = null;

        if (original != null
                && original.getResults() != null
                && !original.getResults().isEmpty()) {

            template = original.getResults().get(0);
        }

        Generation tailGeneration;

        if (template != null) {

            tailGeneration = new Generation(
                    new AssistantMessage(remaining),
                    template.getMetadata()
            );

        } else {

            tailGeneration =
                    new Generation(new AssistantMessage(remaining));
        }

        ChatResponse tailResponse;

        if (original != null) {

            tailResponse = new ChatResponse(
                    List.of(tailGeneration),
                    original.getMetadata()
            );

        } else {

            tailResponse =
                    new ChatResponse(List.of(tailGeneration));
        }

        if (last == null) {

            return ChatClientResponse.builder()
                    .chatResponse(tailResponse)
                    .build();
        }

        return last.mutate()
                .chatResponse(tailResponse)
                .build();
    }
}