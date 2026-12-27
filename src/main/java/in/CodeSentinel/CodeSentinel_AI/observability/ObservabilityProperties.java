package in.CodeSentinel.CodeSentinel_AI.observability;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Part 12 observability settings ({@code app.observability.*}).
 *
 * <p>Model names in {@code pricing} and {@code model-aliases} contain dots, so in YAML they must be written in
 * bracket notation, e.g. {@code "[gpt-5.4-mini]"}; otherwise Spring Boot would split them into nested keys.
 *
 * @param maxUserTagValues         distinct {@code user} tag values kept on cost meters; later users are reported
 *                                 as {@code other} (bounded Prometheus cardinality)
 * @param pricing                  USD per 1M tokens per canonical model name. No built-in prices: they come only
 *                                 from configuration (copied from {@code eval/pricing/openai-2026-12-26.json})
 * @param modelAliases             provider model ids (for example dated snapshots) mapped to a canonical name
 * @param prometheusScrapePassword HTTP Basic password of the {@code prometheus} scrape user (env
 *                                 {@code PROMETHEUS_SCRAPE_PASSWORD}); blank = the scrape endpoint denies everyone
 */
@ConfigurationProperties(prefix = "app.observability")
public record ObservabilityProperties(
        Integer maxUserTagValues,
        Map<String, ModelPrice> pricing,
        Map<String, String> modelAliases,
        String prometheusScrapePassword
) {

    /** Shortest accepted scrape password: a guessable one would make the Basic auth worthless. */
    static final int MIN_PASSWORD_LENGTH = 16;

    /** Upper bound for {@link #maxUserTagValues}. */
    static final int MAX_USER_TAG_VALUES = 10_000;

    /**
     * Price of one model in USD per 1,000,000 tokens.
     *
     * @param inputPerMillion       prompt (input) tokens
     * @param cachedInputPerMillion prompt tokens served from the provider's prompt cache; optional (null = cached
     *                              tokens are charged at {@code inputPerMillion}, a slight overestimate)
     * @param outputPerMillion      completion (output) tokens; 0 for embedding models
     */
    public record ModelPrice(Double inputPerMillion, Double cachedInputPerMillion, Double outputPerMillion) {

        public ModelPrice {
            requirePrice(inputPerMillion, "input-per-million");
            if (cachedInputPerMillion != null) {
                requirePrice(cachedInputPerMillion, "cached-input-per-million");
            }
            requirePrice(outputPerMillion, "output-per-million");
        }

        private static void requirePrice(Double value, String name) {
            if (value == null || value.isNaN() || value.isInfinite() || value < 0) {
                throw new IllegalArgumentException(
                        "app.observability.pricing.*." + name + " must be a finite number >= 0.");
            }
        }
    }

    public ObservabilityProperties {
        maxUserTagValues = maxUserTagValues == null ? 100 : maxUserTagValues;
        if (maxUserTagValues < 1 || maxUserTagValues > MAX_USER_TAG_VALUES) {
            throw new IllegalArgumentException(
                    "app.observability.max-user-tag-values must be between 1 and " + MAX_USER_TAG_VALUES + ".");
        }

        pricing = normalizedKeys(pricing, "pricing");
        modelAliases = normalizedKeys(modelAliases, "model-aliases");
        Map<String, String> aliases = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : modelAliases.entrySet()) {
            String target = e.getValue() == null ? "" : e.getValue().strip().toLowerCase(Locale.ROOT);
            if (!pricing.containsKey(target)) {
                throw new IllegalArgumentException("app.observability.model-aliases." + e.getKey()
                        + " points to a model without a price: " + target);
            }
            aliases.put(e.getKey(), target);
        }
        modelAliases = Map.copyOf(aliases);

        prometheusScrapePassword = prometheusScrapePassword == null ? "" : prometheusScrapePassword.strip();
        if (!prometheusScrapePassword.isEmpty() && prometheusScrapePassword.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("app.observability.prometheus-scrape-password must be at least "
                    + MIN_PASSWORD_LENGTH + " characters (or blank to deny all scrapes).");
        }
    }

    /** Defaults only (no prices, no aliases, scraping denied): for no-op metrics and tests. */
    public static ObservabilityProperties defaults() {
        return new ObservabilityProperties(null, null, null, null);
    }

    /** True when a scrape password is configured; otherwise the Prometheus endpoint denies every request. */
    public boolean scrapeEnabled() {
        return !prometheusScrapePassword.isEmpty();
    }

    /** Never prints the scrape password. */
    @Override
    public String toString() {
        return "ObservabilityProperties[maxUserTagValues=" + maxUserTagValues
                + ", pricedModels=" + pricing.keySet()
                + ", modelAliases=" + modelAliases.keySet()
                + ", prometheusScrapePassword=" + (scrapeEnabled() ? "<set>" : "<blank>") + "]";
    }

    private static <V> Map<String, V> normalizedKeys(Map<String, V> in, String name) {
        if (in == null || in.isEmpty()) {
            return Map.of();
        }
        Map<String, V> out = new LinkedHashMap<>();
        for (Map.Entry<String, V> e : in.entrySet()) {
            String key = e.getKey() == null ? "" : e.getKey().strip().toLowerCase(Locale.ROOT);
            if (key.isEmpty() || e.getValue() == null) {
                throw new IllegalArgumentException("app.observability." + name + " has a blank key or value.");
            }
            out.put(key, e.getValue());
        }
        return Map.copyOf(out);
    }
}
