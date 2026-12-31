package io.github.syedayan990.codesentinel.budget;

import io.github.syedayan990.codesentinel.action.ActionRunService;
import io.github.syedayan990.codesentinel.action.AgentActionDrafter;
import io.github.syedayan990.codesentinel.agent.AgentProperties;
import io.github.syedayan990.codesentinel.agent.AgentReviewer;
import io.github.syedayan990.codesentinel.agent.AgentRunRepository;
import io.github.syedayan990.codesentinel.agent.AgentRunService;
import io.github.syedayan990.codesentinel.agent.TokenBudget;
import io.github.syedayan990.codesentinel.indexing.ChunkEmbedder;
import io.github.syedayan990.codesentinel.rag.RagService;
import io.github.syedayan990.codesentinel.rag.image.ImageReader;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * No billable model call can bypass the daily budget, and the documented exclusions are pinned.
 */
class BudgetWiringTest {

    private static Constructor<?> autowired(Class<?> type) {
        List<Constructor<?>> marked = Arrays.stream(type.getConstructors())
                .filter(c -> c.isAnnotationPresent(Autowired.class)).toList();
        assertThat(marked).as(type.getSimpleName() + " has exactly one @Autowired constructor").hasSize(1);
        return marked.get(0);
    }

    @Test
    void everyComponentThatCallsAModelIsBuiltWithTheLedger() {
        for (Class<?> type : List.of(AgentReviewer.class, AgentActionDrafter.class, RagService.class,
                AgentRunService.class, ActionRunService.class)) {
            assertThat(autowired(type).getParameterTypes()).as(type.getSimpleName()).contains(DailyTokenLedger.class);
        }
        // ImageReader has a single constructor, which Spring uses without @Autowired
        assertThat(ImageReader.class.getConstructors()).as("ImageReader").singleElement()
                .satisfies(c -> assertThat(c.getParameterTypes()).contains(DailyTokenLedger.class));
    }

    @Test
    void indexingEmbeddingsAreExplicitlyExcluded() {
        // policy (see DailyTokenLedger): repository-indexing embeddings are bounded by app.indexing.*, not the
        // per-user daily budget. Pinned here so a change of policy is a deliberate code change.
        for (Constructor<?> c : ChunkEmbedder.class.getDeclaredConstructors()) {
            assertThat(c.getParameterTypes()).doesNotContain(DailyTokenLedger.class);
        }
    }

    /**
     * Every direct model call in production code. A new call site fails this test until it is either metered or
     * added explicitly to the exclusion list.
     */
    @Test
    void everyDirectModelCallSiteIsMeteredOrADocumentedExclusion() throws IOException {
        Pattern call = Pattern.compile("chatModel\\.(call|stream)\\(|embeddingModel\\.(embed|embedForResponse|call)\\("
                + "|chatClient\\.prompt\\(");
        Map<String, Long> sites = new TreeMap<>();
        Path root = Path.of("src/main/java");
        try (Stream<Path> files = Files.walk(root)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                long n = call.matcher(Files.readString(p)).results().count();
                if (n > 0) {
                    sites.put(p.getFileName().toString(), n);
                }
            }
        }
        assertThat(sites).containsOnlyKeys(
                "AgentReviewer.java",              // metered: run budget + daily reservation per call
                "AgentActionDrafter.java",         // metered: run budget + daily reservation per call
                "RagService.java",                 // embedding metered here; chat via BudgetAdvisor (fail closed)
                "ImageReader.java",                // metered: daily reservation before the call, settled in finally
                "ChunkEmbedder.java",              // EXCLUDED: repository indexing (bounded by app.indexing.*)
                "EmbeddingStartupCheck.java");     // EXCLUDED: opt-in operator startup check, off by default
    }

    @Test
    void theLedgerBeanFollowsTheSwitch() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        assertThat(new BudgetConfiguration().dailyTokenLedger(BudgetProperties.defaults(), redis))
                .isInstanceOf(RedisDailyTokenLedger.class);
        assertThat(new BudgetConfiguration().dailyTokenLedger(new BudgetProperties(false, null), redis))
                .isSameAs(DailyTokenLedger.DISABLED);
    }

    @Test
    void budgetPropertiesDefaultsAndValidation() {
        assertThat(BudgetProperties.defaults().enabled()).isTrue();
        // 600,000; app.budget.daily-tokens-per-user / APP_DAILY_TOKENS_PER_USER
        assertThat(BudgetProperties.defaults().dailyTokensPerUser()).isEqualTo(600_000L);
        assertThatThrownBy(() -> new BudgetProperties(true, 7_999L)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("app.budget.daily-tokens-per-user");
    }

    @Test
    void theRunBudgetHasAMeasuredMinimumAndNeverExceedsTheConfiguredTotal() {
        AgentProperties props = AgentProperties.defaults();
        assertThat(TokenBudget.MIN_RUN_BUDGET).isEqualTo(8_000);
        TokenBudget min = TokenBudget.forRun(props, 8_000);
        assertThat(min.maxTotal()).isEqualTo(8_000);
        assertThat(min.maxOutputPerCall()).isEqualTo(props.maxOutputTokensPerCall());
        assertThat(min.maxInputPerCall()).isEqualTo(8_000 - props.maxOutputTokensPerCall());
        assertThat(TokenBudget.forRun(props, 1_000_000).maxTotal()).isEqualTo(props.maxTotalTokens());
        assertThat(TokenBudget.forRun(props, null).maxTotal()).isEqualTo(props.maxTotalTokens());
        for (int bad : new int[]{7_999, 3_000, 1_500, 0, -1, 1_000_001}) {
            assertThatThrownBy(() -> TokenBudget.forRun(props, bad)).as(String.valueOf(bad))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void usageRulesNeverTreatMissingUsageAsZero() {
        assertThat(TokenEstimates.chargedTokens(new DefaultUsage(100, 50), 999)).isEqualTo(150);
        assertThat(TokenEstimates.chargedTokens(null, 999)).isEqualTo(999);
        assertThat(TokenEstimates.chargedTokens(new DefaultUsage(0, 50), 999)).isEqualTo(999);
        assertThat(TokenEstimates.chargedTokens(new DefaultUsage(null, null), 999)).isEqualTo(999);
        assertThat(TokenEstimates.embeddingTokens(new DefaultUsage(12, 0), 99)).isEqualTo(12);
        assertThat(TokenEstimates.embeddingTokens(null, 99)).isEqualTo(99);
        // Stage D: the daily embedding reservation is the conservative byte upper bound (4 bytes + overheads)
        assertThat(TokenEstimates.embeddingUpperBound("abcd"))
                .isEqualTo(4 + TokenEstimates.MESSAGE_OVERHEAD + TokenEstimates.REQUEST_OVERHEAD);
    }

    @Test
    void runSpendIsWrittenOnlyByTheOwningWorkerWithALiveLease() throws Exception {
        Field f = AgentRunRepository.class.getDeclaredField("RECORD_TOKENS");
        f.setAccessible(true);
        String sql = ((String) f.get(null)).replaceAll("\\s+", " ");
        assertThat(sql).contains("SET total_tokens = ?", "worker_id = ?", "status = 'RUNNING'",
                "lease_expires_at > now()");
    }

    @Test
    void budgetErrorsCarryNoInfrastructureDetails() {
        assertThat(new BudgetUnavailableException().getMessage()).doesNotContainIgnoringCase("redis")
                .doesNotContain("localhost").doesNotContain("6380");
        assertThat(new DailyBudgetExceededException(10).getStatus().value()).isEqualTo(429);
        assertThat(new BudgetUnavailableException().getStatus().value()).isEqualTo(503);
    }
}
