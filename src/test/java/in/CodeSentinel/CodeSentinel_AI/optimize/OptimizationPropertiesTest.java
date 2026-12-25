package in.CodeSentinel.CodeSentinel_AI.optimize;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Part 10: every optimization is OFF by default and invalid settings fail startup. */
class OptimizationPropertiesTest {

    private static OptimizationProperties.Cache cacheOn() {
        return new OptimizationProperties.Cache(true, true, null, null, null, null);
    }

    @Test
    void everythingIsOffByDefaultAndOnlyGroundedDefaultsToTrue() {
        for (OptimizationProperties p : List.of(OptimizationProperties.disabled(),
                new OptimizationProperties(null, null, null, null, null))) {
            assertThat(p.enabled()).isFalse();
            assertThat(p.exactCacheOn()).isFalse();
            assertThat(p.semanticCacheOn()).isFalse();
            assertThat(p.symbolIndexOn()).isFalse();
            assertThat(p.modelRoutingOn()).isFalse();
            assertThat(p.parallelRetrievalOn()).isFalse();
            assertThat(p.cache().onlyGrounded()).isTrue();
            assertThat(p.cache().ttl()).isEqualTo(Duration.ofHours(24));
            assertThat(p.cache().semanticMaxDistance()).isEqualTo(0.08);
            assertThat(p.parallelRetrieval().maxConcurrentQueries()).isEqualTo(2);
            assertThat(p.router().allowedModels()).isEmpty();
            assertThat(p.router().cheapModel()).isNull();
        }
    }

    @Test
    void aFeatureRunsOnlyWithTheMasterSwitchAndItsOwnSwitch() {
        OptimizationProperties featureOnly = new OptimizationProperties(false, cacheOn(),
                new OptimizationProperties.SymbolIndex(true), null, new OptimizationProperties.ParallelRetrieval(true, 2));
        assertThat(featureOnly.exactCacheOn()).isFalse();
        assertThat(featureOnly.symbolIndexOn()).isFalse();
        assertThat(featureOnly.parallelRetrievalOn()).isFalse();

        OptimizationProperties masterOnly = new OptimizationProperties(true, null, null, null, null);
        assertThat(masterOnly.exactCacheOn()).isFalse();
        assertThat(masterOnly.semanticCacheOn()).isFalse();
        assertThat(masterOnly.symbolIndexOn()).isFalse();
        assertThat(masterOnly.modelRoutingOn()).isFalse();
        assertThat(masterOnly.parallelRetrievalOn()).isFalse();

        OptimizationProperties semanticWithoutExact = new OptimizationProperties(true,
                new OptimizationProperties.Cache(false, true, null, null, null, null), null, null, null);
        assertThat(semanticWithoutExact.semanticCacheOn()).isFalse();

        OptimizationProperties both = new OptimizationProperties(true, cacheOn(), null, null, null);
        assertThat(both.exactCacheOn()).isTrue();
        assertThat(both.semanticCacheOn()).isTrue();
    }

    @Test
    void ungroundedCachingAndOutOfRangeCacheSettingsFailStartup() {
        assertThatThrownBy(() -> new OptimizationProperties.Cache(true, false, null, null, null, false))
                .hasMessageContaining("only-grounded=false is not supported");
        assertThatThrownBy(() -> new OptimizationProperties.Cache(null, null, Duration.ofSeconds(30), null, null, null))
                .hasMessageContaining("ttl");
        assertThatThrownBy(() -> new OptimizationProperties.Cache(null, null, Duration.ofDays(8), null, null, null))
                .hasMessageContaining("ttl");
        assertThatThrownBy(() -> new OptimizationProperties.Cache(null, null, null, 0.0, null, null))
                .hasMessageContaining("semantic-max-distance");
        assertThatThrownBy(() -> new OptimizationProperties.Cache(null, null, null, 0.31, null, null))
                .hasMessageContaining("semantic-max-distance");
        assertThatThrownBy(() -> new OptimizationProperties.Cache(null, null, null, null, 0, null))
                .hasMessageContaining("max-entries-per-repo");
        assertThatThrownBy(() -> new OptimizationProperties.ParallelRetrieval(true, 0))
                .hasMessageContaining("max-concurrent-queries");
        assertThatThrownBy(() -> new OptimizationProperties.ParallelRetrieval(true, 17))
                .hasMessageContaining("max-concurrent-queries");
    }

    @Test
    void routingNeedsAnAllowListAndConfiguredModelsInIt() {
        assertThatThrownBy(() -> new OptimizationProperties.Router(true, "cheap-a", null, null))
                .hasMessageContaining("allowed-models");
        assertThatThrownBy(() -> new OptimizationProperties.Router(true, null, null, List.of("cheap-a")))
                .hasMessageContaining("cheap-model");
        assertThatThrownBy(() -> new OptimizationProperties.Router(true, "cheap-b", null, List.of("cheap-a")))
                .hasMessageContaining("cheap-model");
        assertThatThrownBy(() -> new OptimizationProperties.Router(true, "cheap-a", "smart-z", List.of("cheap-a")))
                .hasMessageContaining("smart-model");

        OptimizationProperties.Router ok = new OptimizationProperties.Router(true, " cheap-a ", " ",
                List.of("cheap-a", " smart-b ", "cheap-a", ""));
        assertThat(ok.cheapModel()).isEqualTo("cheap-a");
        assertThat(ok.smartModel()).isNull();
        assertThat(ok.allowedModels()).containsExactly("cheap-a", "smart-b");
        assertThat(ok.allows("smart-b")).isTrue();
        assertThat(ok.allows("other")).isFalse();
        assertThat(ok.allows(null)).isFalse();
        // with routing off nothing is required
        assertThat(new OptimizationProperties.Router(false, null, null, null).allowedModels()).isEmpty();
    }
}
