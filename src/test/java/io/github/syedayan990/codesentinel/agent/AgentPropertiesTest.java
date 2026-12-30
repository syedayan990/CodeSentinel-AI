package io.github.syedayan990.codesentinel.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Validation of app.agent.*: direct construction, Spring binding in a minimal context (no
 * application component scan, database, Redis or OpenAI), and the shipped application.yml.
 */
class AgentPropertiesTest {

    /** Builds properties from kebab-case names; absent names stay null (= default). */
    private static AgentProperties of(Map<String, Integer> v) {
        return new AgentProperties(v.get("default-max-steps"), v.get("hard-max-steps"), v.get("max-total-tokens"),
                v.get("max-input-tokens-per-call"), v.get("max-output-tokens-per-call"), v.get("max-diff-chars"),
                v.get("max-file-lines"), v.get("max-file-output-chars"), v.get("max-search-results"),
                v.get("max-pr-files"), v.get("max-total-tool-output-chars"));
    }

    private static AgentProperties of(String name, int value) {
        return of(Map.of(name, value));
    }

    private static void assertRejected(Map<String, Integer> values, String messagePart) {
        assertThatThrownBy(() -> of(values))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(messagePart);
    }

    private static void assertRejected(String name, int value) {
        assertRejected(Map.of(name, value), "app.agent." + name + " must be greater than zero");
    }

    private static void assertDefaults(AgentProperties p) {
        assertThat(p.defaultMaxSteps()).isEqualTo(8);
        assertThat(p.hardMaxSteps()).isEqualTo(15);
        assertThat(p.maxTotalTokens()).isEqualTo(60_000);
        assertThat(p.maxInputTokensPerCall()).isEqualTo(20_000);
        assertThat(p.maxOutputTokensPerCall()).isEqualTo(1_000);
        assertThat(p.maxDiffChars()).isEqualTo(60_000);
        assertThat(p.maxFileLines()).isEqualTo(300);
        assertThat(p.maxFileOutputChars()).isEqualTo(30_000);
        assertThat(p.maxSearchResults()).isEqualTo(8);
        assertThat(p.maxPrFiles()).isEqualTo(300);
        assertThat(p.maxTotalToolOutputChars()).isEqualTo(120_000);
    }

    // ------------------------------------------------------------------ defaults and valid values

    @Test
    void missingValuesReceiveTheDefaults() {
        assertDefaults(AgentProperties.defaults());
        assertDefaults(of(Map.of()));
    }

    @Test
    void validCustomConfigurationIsKeptUnchanged() {
        AgentProperties p = new AgentProperties(3, 10, 5_000, 3_000, 2_000, 100, 50, 400, 2, 20, 900);
        assertThat(p.defaultMaxSteps()).isEqualTo(3);
        assertThat(p.hardMaxSteps()).isEqualTo(10);
        assertThat(p.maxTotalTokens()).isEqualTo(5_000);
        assertThat(p.maxInputTokensPerCall()).isEqualTo(3_000);
        assertThat(p.maxOutputTokensPerCall()).isEqualTo(2_000);   // 3,000 + 2,000 fits exactly
        assertThat(p.maxDiffChars()).isEqualTo(100);
        assertThat(p.maxFileLines()).isEqualTo(50);
        assertThat(p.maxFileOutputChars()).isEqualTo(400);
        assertThat(p.maxSearchResults()).isEqualTo(2);
        assertThat(p.maxPrFiles()).isEqualTo(20);
        assertThat(p.maxTotalToolOutputChars()).isEqualTo(900);
    }

    @Test
    void boundaryValuesAreAccepted() {
        AgentProperties p = of(Map.of("default-max-steps", 1, "hard-max-steps", 1));
        assertThat(p.defaultMaxSteps()).isEqualTo(1);
        assertThat(p.hardMaxSteps()).isEqualTo(1);
        assertThat(of(Map.of("default-max-steps", 15, "hard-max-steps", 15)).defaultMaxSteps()).isEqualTo(15);
    }

    // ------------------------------------------------------------------ steps

    @Test
    void zeroDefaultStepsAreRejected() {
        assertRejected("default-max-steps", 0);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, -15, Integer.MIN_VALUE})
    void negativeStepLimitsAreRejected(int value) {
        assertRejected("default-max-steps", value);
        assertRejected("hard-max-steps", value);
    }

    @Test
    void zeroHardStepsAreRejected() {
        assertRejected("hard-max-steps", 0);
    }

    @Test
    void defaultStepsAboveTheHardMaximumAreRejected() {
        assertRejected(Map.of("default-max-steps", 11, "hard-max-steps", 10),
                "app.agent.default-max-steps (11) must not exceed app.agent.hard-max-steps (10)");
        // the default of 8 against an explicit lower hard maximum
        assertRejected(Map.of("hard-max-steps", 5), "app.agent.default-max-steps (8)");
    }

    @Test
    void hardMaximumAboveFifteenIsRejectedNotClamped() {
        assertRejected(Map.of("hard-max-steps", 16), "app.agent.hard-max-steps must not exceed 15 (was 16)");
        assertRejected(Map.of("default-max-steps", 8, "hard-max-steps", 1000), "must not exceed 15");
    }

    // ------------------------------------------------------------------ tokens

    @ParameterizedTest
    @ValueSource(ints = {0, -1, Integer.MIN_VALUE})
    void zeroOrNegativeAggregateTokenBudgetIsRejected(int value) {
        assertRejected("max-total-tokens", value);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void zeroOrNegativePerCallTokenLimitsAreRejected(int value) {
        assertRejected("max-input-tokens-per-call", value);
        assertRejected("max-output-tokens-per-call", value);
    }

    @Test
    void inputLimitAboveTheAggregateBudgetIsRejected() {
        assertRejected(Map.of("max-total-tokens", 10_000, "max-input-tokens-per-call", 10_001,
                        "max-output-tokens-per-call", 1),
                "app.agent.max-input-tokens-per-call (10001) must not exceed app.agent.max-total-tokens (10000)");
    }

    @Test
    void outputLimitAboveTheAggregateBudgetIsRejected() {
        assertRejected(Map.of("max-total-tokens", 10_000, "max-input-tokens-per-call", 1,
                        "max-output-tokens-per-call", 10_001),
                "app.agent.max-output-tokens-per-call (10001) must not exceed app.agent.max-total-tokens (10000)");
    }

    @Test
    void combinedPerCallBoundsAboveTheAggregateBudgetAreRejected() {
        assertRejected(Map.of("max-total-tokens", 10_000, "max-input-tokens-per-call", 9_500,
                        "max-output-tokens-per-call", 501),
                "app.agent.max-input-tokens-per-call + app.agent.max-output-tokens-per-call (10001)");
        // the defaults (20,000 + 1,000) against an explicit smaller budget
        assertRejected(Map.of("max-total-tokens", 20_500), "(21000) must not exceed app.agent.max-total-tokens (20500)");
        assertRejected(Map.of("max-total-tokens", 20_999), "(21000) must not exceed app.agent.max-total-tokens (20999)");
        assertThat(of("max-total-tokens", 21_000).maxTotalTokens()).isEqualTo(21_000);   // exact fit is allowed
    }

    @Test
    void combinedCheckDoesNotOverflow() {
        assertRejected(Map.of("max-total-tokens", Integer.MAX_VALUE, "max-input-tokens-per-call", Integer.MAX_VALUE,
                "max-output-tokens-per-call", 1), "must not exceed app.agent.max-total-tokens");
    }

    // ------------------------------------------------------------------ other limits

    @ParameterizedTest
    @ValueSource(ints = {0, -1, Integer.MIN_VALUE})
    void zeroOrNegativeToolLimitsAreRejected(int value) {
        for (String name : new String[]{"max-diff-chars", "max-file-lines", "max-file-output-chars",
                "max-search-results", "max-pr-files", "max-total-tool-output-chars"}) {
            assertRejected(name, value);
        }
    }

    @Test
    void eachToolLimitIsIndependentlyConfigurable() {
        assertThat(of("max-diff-chars", 1).maxDiffChars()).isEqualTo(1);
        assertThat(of("max-file-lines", 1).maxFileLines()).isEqualTo(1);
        assertThat(of("max-file-output-chars", 1).maxFileOutputChars()).isEqualTo(1);
        assertThat(of("max-search-results", 1).maxSearchResults()).isEqualTo(1);
        assertThat(of("max-pr-files", 1).maxPrFiles()).isEqualTo(1);
        assertThat(of("max-total-tool-output-chars", 1).maxTotalToolOutputChars()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ Spring binding

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(AgentProperties.class)
    static class BindingConfig {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(BindingConfig.class);

    @Test
    void springBindsDefaultsWhenNothingIsConfigured() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertDefaults(ctx.getBean(AgentProperties.class));
        });
    }

    @Test
    void springBindsKebabCaseValuesAndKeepsDefaultsForTheRest() {
        runner.withPropertyValues("app.agent.default-max-steps=4", "app.agent.hard-max-steps=12",
                        "app.agent.max-total-tokens=40000", "app.agent.max-pr-files=50")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    AgentProperties p = ctx.getBean(AgentProperties.class);
                    assertThat(p.defaultMaxSteps()).isEqualTo(4);
                    assertThat(p.hardMaxSteps()).isEqualTo(12);
                    assertThat(p.maxTotalTokens()).isEqualTo(40_000);
                    assertThat(p.maxPrFiles()).isEqualTo(50);
                    assertThat(p.maxInputTokensPerCall()).isEqualTo(20_000);
                    assertThat(p.maxOutputTokensPerCall()).isEqualTo(1_000);
                    assertThat(p.maxTotalToolOutputChars()).isEqualTo(120_000);
                });
    }

    @Test
    void invalidConfiguredValuesFailContextStartupWithAClearMessage() {
        Map<String, String> invalid = new HashMap<>();
        invalid.put("app.agent.default-max-steps=0", "app.agent.default-max-steps must be greater than zero");
        invalid.put("app.agent.hard-max-steps=16", "app.agent.hard-max-steps must not exceed 15");
        invalid.put("app.agent.max-search-results=-1", "app.agent.max-search-results must be greater than zero");
        invalid.put("app.agent.max-total-tokens=15000", "app.agent.max-input-tokens-per-call (20000) must not exceed");
        invalid.forEach((property, message) -> runner.withPropertyValues(property).run(ctx -> {
            assertThat(ctx).as(property).hasFailed();
            assertThat(ctx.getStartupFailure()).as(property).rootCause()
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(message);
        }));
    }

    @Test
    void shippedApplicationYmlBindsToTheSpecifiedValues() throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml"))
                .forEach(ps -> env.getPropertySources().addLast(ps));
        AgentProperties p = Binder.get(env).bind("app.agent", AgentProperties.class).get();
        assertDefaults(p);
        // the existing model setting is untouched and fits the agent's per-call output bound
        assertThat(env.getProperty("spring.ai.openai.chat.max-completion-tokens", Integer.class)).isEqualTo(1000);
        assertThat(env.getProperty("spring.ai.openai.chat.model")).isEqualTo("gpt-5.4-mini");
    }
}
