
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

@Service
public class RagService {

    private static final Logger log =
            LoggerFactory.getLogger(RagService.class);

    private final PermissionFilter permissionFilter;
    private final EmbeddingModel embeddingModel;
    private final HybridRetriever retriever;
    private final PromptBuilder promptBuilder;
    private final CitationExtractor citationExtractor;
    private final GroundingVerifier groundingVerifier;
    private final RagProperties props;
    private final ChatClient chatClient;

    public RagService(
            PermissionFilter permissionFilter,
            EmbeddingModel embeddingModel,
            HybridRetriever retriever,
            PromptBuilder promptBuilder,
            CitationExtractor citationExtractor,
            GroundingVerifier groundingVerifier,
            RagProperties props,
            ChatClient.Builder chatClientBuilder
    ) {
        this.permissionFilter = permissionFilter;
        this.embeddingModel = embeddingModel;
        this.retriever = retriever;
        this.promptBuilder = promptBuilder;
        this.citationExtractor = citationExtractor;
        this.groundingVerifier = groundingVerifier;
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
        // Exact identifier or keyword matches always reach the model.
        boolean nothingRelevant = rr.chunks().isEmpty()
                || (
                rr.keywordHits() == 0
                        && rr.identifierHits() == 0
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

            logOutcome(userId, repoId, question, answer, rr.identifierHits(), null);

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

            // Exception types only: provider messages can echo keys or request details.
            log.error(
                    "LLM call failed for userId={} repoId={} errorType={}",
                    userId,
                    repoId,
                    errorTypes(e)
            );

            throw new ApiException(
                    HttpStatus.BAD_GATEWAY,
                    "LLM_UNAVAILABLE",
                    "The AI model is temporarily unavailable. Please try again."
            );
        }

        String rawText = extractText(response);

        List<ScoredChunk> included = prompt.included();

        // Extract only citation IDs belonging to supplied excerpts.
        List<Integer> validIds =
                citationExtractor.extract(rawText, included.size());

        boolean found = !isNotFound(rawText, !validIds.isEmpty());

        List<Citation> citations = List.of();
        String answerText = ChatAnswer.NOT_FOUND_MESSAGE;
        GroundingVerifier.Outcome grounding = null;

        if (found) {

            // Claim-level evidence check on the model's raw output
            // (before invalid citation markers are removed).
            grounding = groundingVerifier.verify(rawText, included);

            // Remove invalid citation references from the displayed answer.
            // Code blocks and subscripts such as arr[0] are left untouched.
            answerText = citationExtractor.sanitize(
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

        // Grounded only when every claim cites valid excerpts and every named
        // identifier / quoted code line exists in that evidence (see GroundingVerifier).
        boolean grounded = grounding == GroundingVerifier.Outcome.GROUNDED;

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

        logOutcome(userId, repoId, question, chatAnswer, rr.identifierHits(), grounding);

        return chatAnswer;
    }

    /**
     * The model signals "not in this repository" with {@link PromptBuilder#NOT_FOUND_TOKEN}.
     * Tolerates surrounding whitespace, quotes, backticks, emphasis and trailing
     * punctuation; a token embedded in a longer answer counts only when the answer
     * has no valid citations (an uncited answer that also says "not found").
     */
    static boolean isNotFound(String rawText, boolean hasValidCitations) {

        if (rawText == null) {
            return true;
        }

        String core = rawText.strip()
                .replaceAll("^[\\s`*_\"'>]+", "")
                .replaceAll("[\\s`*_\"'.!:]+$", "");

        if (PromptBuilder.NOT_FOUND_TOKEN.equals(core)) {
            return true;
        }

        return rawText.contains(PromptBuilder.NOT_FOUND_TOKEN) && !hasValidCitations;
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

            // Exception types only: provider messages can echo keys or request details.
            log.error("Question embedding failed errorType={}", errorTypes(e));

            throw new ApiException(
                    HttpStatus.BAD_GATEWAY,
                    "LLM_UNAVAILABLE",
                    "The AI model is temporarily unavailable. Please try again."
            );
        }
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

    /** Simple class names along the cause chain (no messages), e.g. "NonTransientAiException<-IOException". */
    static String errorTypes(Throwable e) {
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        for (Throwable t = e; t != null && depth < 4; t = t.getCause(), depth++) {
            if (depth > 0) {
                sb.append("<-");
            }
            sb.append(t.getClass().getSimpleName());
        }
        return sb.toString();
    }

    private static long elapsedMs(long startNanos) {

        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private static void logOutcome(
            Long userId,
            Long repoId,
            String question,
            ChatAnswer answer,
            int identifierHits,
            GroundingVerifier.Outcome grounding
    ) {

        log.info(
                "RAG userId={} repoId={} questionChars={} "
                        + "vectorHits={} keywordHits={} identifierHits={} excerpts={} "
                        + "bestDistance={} llmCalled={} found={} "
                        + "grounded={} grounding={} citations={} tokens={} latencyMs={}",

                userId,
                repoId,
                question.length(),
                answer.retrieval().vectorHits(),
                answer.retrieval().keywordHits(),
                identifierHits,
                answer.retrieval().excerptsSent(),
                answer.retrieval().bestDistance(),
                answer.llmCalled(),
                answer.found(),
                answer.grounded(),
                grounding,
                answer.citations().size(),
                answer.usage() == null
                        ? null
                        : answer.usage().totalTokens(),
                answer.latencyMs()
        );
    }
}
