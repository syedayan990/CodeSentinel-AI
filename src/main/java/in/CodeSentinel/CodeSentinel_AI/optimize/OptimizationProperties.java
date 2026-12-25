package in.CodeSentinel.CodeSentinel_AI.optimize;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;

/**
 * Part 10 cost / latency switches ({@code app.optimization.*}). Registered through ConfigurationPropertiesScan.
 *
 * <p><b>Everything is OFF by default.</b> A feature runs only when the master switch {@code enabled} AND its own
 * switch are true, so an unset or partial configuration never changes behaviour. Invalid values fail startup.
 * There is deliberately no budget setting here: the daily token budget is {@code app.budget} (RedisDailyTokenLedger).
 *
 * <pre>
 * app.optimization:
 *   enabled: false
 *   cache:            { enabled: false, semantic-enabled: false, ttl: 24h, semantic-max-distance: 0.08,
 *                       max-entries-per-repo: 500, only-grounded: true }
 *   symbol-index:     { enabled: false }
 *   router:           { enabled: false, cheap-model: ..., smart-model: ..., allowed-models: [...] }
 *   parallel-retrieval: { enabled: false, max-concurrent-queries: 2 }
 * </pre>
 */
@ConfigurationProperties(prefix = "app.optimization")
public record OptimizationProperties(
        Boolean enabled,
        Cache cache,
        SymbolIndex symbolIndex,
        Router router,
        ParallelRetrieval parallelRetrieval
) {

    public OptimizationProperties {
        enabled = enabled != null && enabled;
        cache = cache == null ? new Cache(null, null, null, null, null, null) : cache;
        symbolIndex = symbolIndex == null ? new SymbolIndex(null) : symbolIndex;
        router = router == null ? new Router(null, null, null, null) : router;
        parallelRetrieval = parallelRetrieval == null ? new ParallelRetrieval(null, null) : parallelRetrieval;
    }

    /** Everything off (the default, and what tests and the isolated eval context use). */
    public static OptimizationProperties disabled() {
        return new OptimizationProperties(null, null, null, null, null);
    }

    public boolean exactCacheOn() {
        return enabled && cache.enabled();
    }

    public boolean semanticCacheOn() {
        return exactCacheOn() && cache.semanticEnabled();
    }

    public boolean symbolIndexOn() {
        return enabled && symbolIndex.enabled();
    }

    public boolean modelRoutingOn() {
        return enabled && router.enabled();
    }

    public boolean parallelRetrievalOn() {
        return enabled && parallelRetrieval.enabled();
    }

    /**
     * @param ttl                 how long a cached answer may be served (exact and semantic), 1 minute .. 7 days
     * @param semanticMaxDistance cosine distance at or under which two questions with equal guards count as the same
     *                            question, (0, 0.3]; calibrate with OptimizationEvalIT before enabling
     * @param maxEntriesPerRepo   semantic-cache rows kept per repository (oldest dropped), 1 .. 100000
     * @param onlyGrounded        must stay true: only answers that passed the grounding check are ever cached
     */
    public record Cache(Boolean enabled, Boolean semanticEnabled, Duration ttl, Double semanticMaxDistance,
                        Integer maxEntriesPerRepo, Boolean onlyGrounded) {
        public Cache {
            enabled = enabled != null && enabled;
            semanticEnabled = semanticEnabled != null && semanticEnabled;
            ttl = ttl == null ? Duration.ofHours(24) : ttl;
            semanticMaxDistance = semanticMaxDistance == null ? 0.08 : semanticMaxDistance;
            maxEntriesPerRepo = maxEntriesPerRepo == null ? 500 : maxEntriesPerRepo;
            onlyGrounded = onlyGrounded == null || onlyGrounded;
            if (ttl.compareTo(Duration.ofMinutes(1)) < 0 || ttl.compareTo(Duration.ofDays(7)) > 0) {
                throw new IllegalArgumentException("app.optimization.cache.ttl must be between 1 minute and 7 days.");
            }
            if (!(semanticMaxDistance > 0 && semanticMaxDistance <= 0.3)) {
                throw new IllegalArgumentException("app.optimization.cache.semantic-max-distance must be in (0, 0.3].");
            }
            if (maxEntriesPerRepo < 1 || maxEntriesPerRepo > 100_000) {
                throw new IllegalArgumentException(
                        "app.optimization.cache.max-entries-per-repo must be between 1 and 100000.");
            }
            if (!onlyGrounded) {
                throw new IllegalArgumentException("app.optimization.cache.only-grounded=false is not supported: "
                        + "ungrounded answers are never cached.");
            }
        }
    }

    /** Answers pure "where is X?" questions from the symbol index (no embedding, no model call). */
    public record SymbolIndex(Boolean enabled) {
        public SymbolIndex {
            enabled = enabled != null && enabled;
        }
    }

    /**
     * Cheap / smart model routing for the RAG chat. No model name is built in: with routing enabled,
     * {@code allowed-models} must list every model it may choose and {@code cheap-model} must be one of them;
     * {@code smart-model} empty = keep the configured {@code spring.ai.openai.chat.model}.
     */
    public record Router(Boolean enabled, String cheapModel, String smartModel, List<String> allowedModels) {
        public Router {
            enabled = enabled != null && enabled;
            cheapModel = blankToNull(cheapModel);
            smartModel = blankToNull(smartModel);
            allowedModels = allowedModels == null ? List.of()
                    : allowedModels.stream().map(String::strip).filter(s -> !s.isEmpty()).distinct().toList();
            if (enabled) {
                if (allowedModels.isEmpty()) {
                    throw new IllegalArgumentException(
                            "app.optimization.router.allowed-models must list the models routing may use.");
                }
                if (cheapModel == null || !allowedModels.contains(cheapModel)) {
                    throw new IllegalArgumentException(
                            "app.optimization.router.cheap-model must be set and listed in allowed-models.");
                }
                if (smartModel != null && !allowedModels.contains(smartModel)) {
                    throw new IllegalArgumentException(
                            "app.optimization.router.smart-model must be listed in allowed-models.");
                }
            }
        }

        public boolean allows(String model) {
            return model != null && allowedModels.contains(model);
        }
    }

    /**
     * Keyword and identifier SQL started before the question embedding, on virtual threads, at most
     * {@code max-concurrent-queries} at a time across the whole application (1 .. 16; also capped below the
     * connection-pool size at startup). A query that cannot get a slot immediately runs on the request thread.
     */
    public record ParallelRetrieval(Boolean enabled, Integer maxConcurrentQueries) {
        public ParallelRetrieval {
            enabled = enabled != null && enabled;
            maxConcurrentQueries = maxConcurrentQueries == null ? 2 : maxConcurrentQueries;
            if (maxConcurrentQueries < 1 || maxConcurrentQueries > 16) {
                throw new IllegalArgumentException(
                        "app.optimization.parallel-retrieval.max-concurrent-queries must be between 1 and 16.");
            }
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }
}
