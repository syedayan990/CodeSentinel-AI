package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.budget.BudgetProperties;
import in.CodeSentinel.CodeSentinel_AI.budget.TokenEstimates;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Answer-policy fix: the daily-budget reservation of ONE full-size chat request with the new settings (36,000-char
 * context, 12 excerpts, max-completion-tokens 2500, the v2 system prompt, a 2,000-char question), computed with the
 * production {@link TokenEstimates#upperBound} exactly as BudgetAdvisor does. Prints the breakdown (sizes only).
 */
class RagReservationMathTest {

    // Mirrors application.yml; max-distance follows the Phase O3 calibration (0.80 -> 0.70). It does not enter this math.
    private static final RagProperties PROD = new RagProperties(40, 30, 12, 60, 0.70, 36000);

    @Test
    void aFullSizeChatRequestReservesAtMostAboutFortyThousandTokens() {
        // 12 ASCII excerpts large enough to fill the 36,000-char context budget
        List<ScoredChunk> chunks = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            String content = ("x".repeat(99) + "\n").repeat(30);       // 3,000 chars each
            chunks.add(new ScoredChunk(new RetrievedChunk(i, "src/main/java/com/acme/pkg/File" + i + ".java",
                    "File" + i + ".method", "METHOD", 1, 30, content, "sha"), 0.1, 0.2, 1.0));
        }
        String question = "q".repeat(2000);                                  // ChatRequest max

        PromptBuilder.BuiltPrompt p = new PromptBuilder(PROD).build(question, chunks);
        int systemBytes = PromptBuilder.SYSTEM_PROMPT.getBytes(StandardCharsets.UTF_8).length;
        int userBytes = p.user().getBytes(StandardCharsets.UTF_8).length;
        long reservation = TokenEstimates.upperBound(
                List.of(new SystemMessage(p.system()), new UserMessage(p.user())), List.of(),
                PROD.maxCompletionTokens());
        long embedding = TokenEstimates.embeddingUpperBound(question);

        long expected = TokenEstimates.REQUEST_OVERHEAD + PROD.maxCompletionTokens()
                + TokenEstimates.MESSAGE_OVERHEAD + systemBytes + "system".length()
                + TokenEstimates.MESSAGE_OVERHEAD + userBytes + "user".length();
        assertThat(reservation).isEqualTo(expected);
        assertThat(p.user().length() - question.length() - "<context>\n</context>\n\n<question>\n\n</question>".length())
                .as("context part within max-context-chars").isLessThanOrEqualTo(36000);
        assertThat(reservation + embedding).isLessThan(45_000);

        long daily = BudgetProperties.DEFAULT_DAILY_TOKENS;
        System.out.printf("RESERVATION excerpts=%d systemBytes=%d userBytes=%d chat=%d embedding=%d total=%d "
                        + "daily=%d fullSizeReservationsBackToBack=%d%n",
                p.included().size(), systemBytes, userBytes, reservation, embedding, reservation + embedding,
                daily, daily / (reservation + embedding));
    }

    // ------------------------------------------------------------------ Phase H: a maximum-size OVERVIEW question

    private static List<ScoredChunk> fullContext() {
        List<ScoredChunk> chunks = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            String content = ("x".repeat(99) + "\n").repeat(30);
            chunks.add(new ScoredChunk(new RetrievedChunk(i, "src/main/java/com/acme/pkg/File" + i + ".java",
                    "File" + i + ".method", "METHOD", 1, 30, content, "sha"), 0.1, 0.2, 1.0));
        }
        return chunks;
    }

    private static long chat(PromptBuilder.BuiltPrompt p, int cap) {
        return TokenEstimates.upperBound(List.of(new SystemMessage(p.system()), new UserMessage(p.user())), List.of(), cap);
    }

    @Test
    void aMaximumSizeOverviewQuestionReservesTheDeepCap() {
        assertThat(PROD.maxCompletionTokensFor(QuestionIntent.Type.OVERVIEW)).isEqualTo(3500);
        assertThat(PROD.maxCompletionTokensFor(QuestionIntent.Type.LOOKUP)).isEqualTo(2500);
        String question = "explain this repo " + "q".repeat(1982);                 // 2,000 chars, an OVERVIEW
        assertThat(question).hasSize(2000);
        assertThat(QuestionIntent.type(question)).isEqualTo(QuestionIntent.Type.OVERVIEW);
        PromptBuilder builder = new PromptBuilder(PROD);

        // (a) a first question: no history, no rewrite (an English question with terms is not rewritten)
        PromptBuilder.BuiltPrompt first = builder.build(question, fullContext(), ConversationHistory.EMPTY,
                QuestionIntent.Type.OVERVIEW);
        long firstChat = chat(first, 3500);
        long ordinaryChat = chat(builder.build(question, fullContext(), ConversationHistory.EMPTY,
                QuestionIntent.Type.GENERAL), 2500);
        long embedding = TokenEstimates.embeddingUpperBound(question);
        int shapeBytes = PromptBuilder.answerShapeBlock(QuestionIntent.Type.OVERVIEW).getBytes(StandardCharsets.UTF_8).length;

        // (b) the worst case: a follow-up with 3 full history turns (2,000 + 4,000 chars each) and a query rewrite
        List<in.CodeSentinel.CodeSentinel_AI.rag.api.HistoryTurn> turns = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            turns.add(new in.CodeSentinel.CodeSentinel_AI.rag.api.HistoryTurn("h".repeat(2000), "a".repeat(4000)));
        }
        ConversationHistory history = ConversationHistory.of(turns);
        PromptBuilder.BuiltPrompt follow = builder.build(question, fullContext(), history, QuestionIntent.Type.OVERVIEW);
        long followChat = chat(follow, 3500);
        long rewrite = TokenEstimates.upperBound(List.of(new SystemMessage(QueryRewriter.SYSTEM_PROMPT),
                new UserMessage(QueryRewriter.userMessage(question, history))), List.of(),
                PROD.queryRewrite().maxCompletionTokens());
        long followEmbedding = TokenEstimates.embeddingUpperBound(question + " " + "h".repeat(2000));

        long daily = BudgetProperties.DEFAULT_DAILY_TOKENS;
        long firstTotal = firstChat + embedding;
        long worstTotal = followChat + rewrite + followEmbedding;
        assertThat(firstTotal).isLessThan(48_000);
        assertThat(worstTotal).isLessThan(daily);
        System.out.printf("OVERVIEW-RESERVATION shapeBytes=%d ordinaryChat(2500)=%d overviewChat(3500)=%d "
                        + "difference=%d embedding=%d firstTotal=%d perDay=%d | worst: chat=%d rewrite=%d "
                        + "embedding=%d total=%d perDay=%d%n",
                shapeBytes, ordinaryChat, firstChat, firstChat - ordinaryChat, embedding, firstTotal,
                daily / firstTotal, followChat, rewrite, followEmbedding, worstTotal, daily / worstTotal);
    }

    // ------------------------------------------------------------------ Phase I: overview budget 16 / 48,000

    @Test
    void aMaximumSizeOverviewQuestionWithThePhaseIBudget() {
        assertThat(PROD.finalTopKFor(true)).isEqualTo(16);
        assertThat(PROD.maxContextCharsFor(true)).isEqualTo(48_000);
        assertThat(PROD.maxContextCharsFor(false)).isEqualTo(36_000);
        List<ScoredChunk> chunks = new ArrayList<>();
        for (int i = 1; i <= 16; i++) {
            String content = ("x".repeat(99) + "\n").repeat(30);                    // 3,000 chars each
            chunks.add(new ScoredChunk(new RetrievedChunk(i, "src/main/java/com/acme/pkg/File" + i + ".java",
                    "File" + i + ".method", "METHOD", 1, 30, content, "sha"), 0.1, 0.2, 1.0));
        }
        String question = "explain this repo " + "q".repeat(1982);
        PromptBuilder.BuiltPrompt p = new PromptBuilder(PROD).build(question, chunks, ConversationHistory.EMPTY,
                QuestionIntent.Type.OVERVIEW, PROD.maxContextCharsFor(true));
        long chat = TokenEstimates.upperBound(List.of(new SystemMessage(p.system()), new UserMessage(p.user())),
                List.of(), PROD.maxCompletionTokensFor(QuestionIntent.Type.OVERVIEW));
        long embedding = TokenEstimates.embeddingUpperBound(question);
        long total = chat + embedding;
        long daily = BudgetProperties.DEFAULT_DAILY_TOKENS;
        assertThat(p.included()).hasSizeBetween(14, 16);
        assertThat(total).isLessThan(60_000);
        System.out.printf("OVERVIEW-I excerpts=%d systemBytes=%d userBytes=%d chat(3500)=%d embedding=%d total=%d "
                        + "perDay=%d%n", p.included().size(), p.system().length(), p.user().length(), chat, embedding,
                total, daily / total);
    }
}
