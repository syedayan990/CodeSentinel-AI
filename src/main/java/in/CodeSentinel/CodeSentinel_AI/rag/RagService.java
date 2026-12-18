
package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;
import in.CodeSentinel.CodeSentinel_AI.rag.api.*;
import in.CodeSentinel.CodeSentinel_AI.repos.Repo;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.embedding.EmbeddingModel;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class RagService {

    private static final Logger log =
            LoggerFactory.getLogger(RagService.class);

    private static final Pattern CITATION_MARKER =
            Pattern.compile("\\[(\\d+(?:\\s*,\\s*\\d+)*)]");

    private final PermissionFilter permissionFilter;
    private final EmbeddingModel embeddingModel;
    private final HybridRetriever retriever;
    private final PromptBuilder promptBuilder;
    private final CitationExtractor citationExtractor;
    private final RagProperties props;
    private final ChatClient chatClient;

    public RagService(
            PermissionFilter permissionFilter,
            EmbeddingModel embeddingModel,
            HybridRetriever retriever,
            PromptBuilder promptBuilder,
            CitationExtractor citationExtractor,
            RagProperties props,
            ChatClient.Builder chatClientBuilder
    ) {
        this.permissionFilter = permissionFilter;
        this.embeddingModel = embeddingModel;
        this.retriever = retriever;
        this.promptBuilder = promptBuilder;
        this.citationExtractor = citationExtractor;
        this.props = props;
        this.chatClient = chatClientBuilder.build();
    }

    public ChatAnswer ask(Long userId, Long repoId, String question) {

        long startNanos = System.nanoTime();

        // Layer 1: Verify repository ownership and indexed state.
        Repo repo = permissionFilter.requireIndexedRepo(userId, repoId);

        // Generate the question embedding outside the retrieval transaction.
        float[] questionVector = embedQuestion(question);

        // Layer 2: Repository and user isolation is enforced in SQL.
        RetrievalResult rr = retriever.retrieve(
                userId,
                repo.getId(),
                question,
                questionVector
        );

        // Pre-LLM not-found gate.
        // maxDistance is provisional and must be calibrated using real evals.
        boolean nothingRelevant = rr.chunks().isEmpty()
                || (
                rr.keywordHits() == 0
                        && rr.bestDistance() != null
                        && rr.bestDistance() > props.maxDistance()
        );

        if (nothingRelevant) {

            ChatAnswer answer = new ChatAnswer(
                    ChatAnswer.NOT_FOUND_MESSAGE,
                    false,
                    false,
                    List.of(),
                    false,
                    null,
                    null,
                    new RetrievalStats(
                            rr.vectorHits(),
                            rr.keywordHits(),
                            0,
                            rr.bestDistance()
                    ),
                    elapsedMs(startNanos)
            );

            logOutcome(userId, repoId, question, answer);

            return answer;
        }

        // Build the prompt using only retrieved repository excerpts.
        PromptBuilder.BuiltPrompt prompt =
                promptBuilder.build(question, rr.chunks());

        ChatResponse response;

        try {

            response = chatClient.prompt()
                    .system(prompt.system())
                    .user(prompt.user())
                    .call()
                    .chatResponse();

        } catch (RuntimeException e) {

            log.error(
                    "LLM call failed for userId={} repoId={}",
                    userId,
                    repoId,
                    e
            );

            throw new ApiException(
                    HttpStatus.BAD_GATEWAY,
                    "LLM_UNAVAILABLE",
                    "The AI model is temporarily unavailable. Please try again."
            );
        }

        String rawText = extractText(response);

        // NOT_FOUND_IN_REPO must be the complete response,
        // not merely a substring inside a longer answer.
        boolean found = !PromptBuilder.NOT_FOUND_TOKEN.equals(rawText);

        List<Citation> citations = List.of();
        String answerText = ChatAnswer.NOT_FOUND_MESSAGE;

        if (found) {

            List<ScoredChunk> included = prompt.included();

            // Extract only citation IDs belonging to supplied excerpts.
            List<Integer> validIds =
                    citationExtractor.extract(rawText, included.size());

            // Remove invalid citation references from the displayed answer.
            answerText = sanitizeCitationMarkers(
                    rawText,
                    included.size()
            );

            citations = validIds.stream()
                    .map(n -> {

                        RetrievedChunk chunk =
                                included.get(n - 1).chunk();

                        return Citation.of(
                                n,
                                repo.getFullName(),
                                chunk.commitSha(),
                                chunk.filePath(),
                                chunk.startLine(),
                                chunk.endLine(),
                                chunk.symbolName()
                        );
                    })
                    .toList();
        }

        // Extract model and token usage metadata.
        ChatResponseMetadata meta = response.getMetadata();

        Usage usage = meta == null ? null : meta.getUsage();

        UsageInfo usageInfo = usage == null
                ? null
                : new UsageInfo(
                usage.getPromptTokens(),
                usage.getCompletionTokens(),
                usage.getTotalTokens()
        );

        /*
         * IMPORTANT:
         * Having a valid citation does not prove that the cited
         * excerpt supports every factual claim.
         *
         * Until claim-level evidence validation is implemented
         * and evaluated, grounded remains false.
         */
        boolean grounded = false;

        ChatAnswer chatAnswer = new ChatAnswer(
                answerText,
                found,
                grounded,
                citations,
                true,
                meta == null ? null : meta.getModel(),
                usageInfo,
                new RetrievalStats(
                        rr.vectorHits(),
                        rr.keywordHits(),
                        prompt.included().size(),
                        rr.bestDistance()
                ),
                elapsedMs(startNanos)
        );

        logOutcome(userId, repoId, question, chatAnswer);

        return chatAnswer;
    }

    private float[] embedQuestion(String question) {

        try {

            var embeddingResponse =
                    embeddingModel.embedForResponse(List.of(question));

            if (embeddingResponse == null
                    || embeddingResponse.getResults() == null
                    || embeddingResponse.getResults().isEmpty()
                    || embeddingResponse.getResults().get(0).getOutput() == null) {

                throw new IllegalStateException(
                        "Embedding API returned an empty result."
                );
            }

            return embeddingResponse
                    .getResults()
                    .get(0)
                    .getOutput();

        } catch (RuntimeException e) {

            log.error("Question embedding failed", e);

            throw new ApiException(
                    HttpStatus.BAD_GATEWAY,
                    "LLM_UNAVAILABLE",
                    "The AI model is temporarily unavailable. Please try again."
            );
        }
    }

    private String sanitizeCitationMarkers(
            String answer,
            int maxId
    ) {

        Matcher matcher = CITATION_MARKER.matcher(answer);

        StringBuffer result = new StringBuffer();

        while (matcher.find()) {

            List<Integer> validIds =
                    citationExtractor.extract(matcher.group(), maxId);

            String replacement = validIds.isEmpty()
                    ? ""
                    : validIds.stream()
                    .map(String::valueOf)
                    .reduce((a, b) -> a + ", " + b)
                    .map(ids -> "[" + ids + "]")
                    .orElse("");

            matcher.appendReplacement(
                    result,
                    Matcher.quoteReplacement(replacement)
            );
        }

        matcher.appendTail(result);

        return result.toString()
                .replaceAll("[ \\t]{2,}", " ")
                .trim();
    }

    private static String extractText(ChatResponse response) {

        if (response == null
                || response.getResult() == null
                || response.getResult().getOutput() == null
                || response.getResult().getOutput().getText() == null) {

            throw new ApiException(
                    HttpStatus.BAD_GATEWAY,
                    "LLM_EMPTY_RESPONSE",
                    "The AI model returned an empty response."
            );
        }

        return response.getResult()
                .getOutput()
                .getText()
                .trim();
    }

    private static long elapsedMs(long startNanos) {

        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private static void logOutcome(
            Long userId,
            Long repoId,
            String question,
            ChatAnswer answer
    ) {

        log.info(
                "RAG userId={} repoId={} questionChars={} "
                        + "vectorHits={} keywordHits={} excerpts={} "
                        + "bestDistance={} llmCalled={} found={} "
                        + "grounded={} citations={} tokens={} latencyMs={}",

                userId,
                repoId,
                question.length(),
                answer.retrieval().vectorHits(),
                answer.retrieval().keywordHits(),
                answer.retrieval().excerptsSent(),
                answer.retrieval().bestDistance(),
                answer.llmCalled(),
                answer.found(),
                answer.grounded(),
                answer.citations().size(),
                answer.usage() == null
                        ? null
                        : answer.usage().totalTokens(),
                answer.latencyMs()
        );
    }
}
