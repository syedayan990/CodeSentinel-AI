package io.github.syedayan990.codesentinel.eval.answer.pricing;

import io.github.syedayan990.codesentinel.eval.answer.json.MiniJson;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A versioned, immutable price list (USD per 1M tokens), identified by its {@code snapshotId}
 * AND the SHA-256 of the exact file bytes, so an edited file that keeps the same id is a
 * different snapshot and cannot be mixed into a resumed run.
 *
 * <p>Model lookup is an exact match or an explicitly listed alias; there is no prefix or
 * fuzzy matching, so an unexpected response model is UNPRICED, never priced as the
 * configured model.
 *
 * <p>Validation: every price is non-negative; a cached-input price must not exceed the
 * uncached input price (the budget's upper bound prices all input as uncached and must never
 * underestimate); sources must be https URLs; dates are ISO yyyy-MM-dd.
 */
public record PricingSnapshot(
        String snapshotId,
        String effectiveDate,
        String retrievedDate,
        String tier,
        List<String> sourceUrls,
        String currency,
        Map<String, ModelPrice> models,
        Map<String, String> aliases,
        String contentSha256
) {

    /** cachedInputPerMillion may be null when the provider publishes no cached price. */
    public record ModelPrice(BigDecimal inputPerMillion, BigDecimal cachedInputPerMillion, BigDecimal outputPerMillion) {
        public ModelPrice {
            requireNonNegative(inputPerMillion, "inputPerMillion", false);
            requireNonNegative(cachedInputPerMillion, "cachedInputPerMillion", true);
            requireNonNegative(outputPerMillion, "outputPerMillion", false);
            if (cachedInputPerMillion != null && cachedInputPerMillion.compareTo(inputPerMillion) > 0) {
                throw new IllegalArgumentException("cachedInputPerMillion exceeds inputPerMillion: "
                        + "the uncached upper bound would underestimate cost");
            }
        }
    }

    public PricingSnapshot {
        if (snapshotId == null || snapshotId.isBlank()) {
            throw new IllegalArgumentException("snapshotId is required");
        }
        requireDate(effectiveDate, "effectiveDate");
        requireDate(retrievedDate, "retrievedDate");
        if (!"USD".equals(currency)) {
            throw new IllegalArgumentException("currency must be USD");
        }
        if (tier == null || tier.isBlank()) {
            throw new IllegalArgumentException("tier is required (for example Standard)");
        }
        if (sourceUrls == null || sourceUrls.isEmpty()) {
            throw new IllegalArgumentException("sourceUrls is required");
        }
        sourceUrls = List.copyOf(sourceUrls);
        for (String u : sourceUrls) {
            if (u == null || !u.startsWith("https://")) {
                throw new IllegalArgumentException("source URL must be https: " + u);
            }
        }
        if (contentSha256 == null || !contentSha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("contentSha256 is required");
        }
        if (models == null || models.isEmpty()) {
            throw new IllegalArgumentException("models is required");
        }
        models = Map.copyOf(models);
        aliases = aliases == null ? Map.of() : Map.copyOf(aliases);
        for (Map.Entry<String, String> a : aliases.entrySet()) {
            if (models.containsKey(a.getKey())) {
                throw new IllegalArgumentException("alias '" + a.getKey() + "' is also a priced model id");
            }
            if (!models.containsKey(a.getValue())) {
                throw new IllegalArgumentException("alias '" + a.getKey() + "' points to unpriced model '" + a.getValue() + "'");
            }
        }
    }

    /** Exact model id, or an explicitly listed alias. Anything else is unpriced. */
    public Optional<String> resolve(String modelId) {
        if (modelId == null) {
            return Optional.empty();
        }
        if (models.containsKey(modelId)) {
            return Optional.of(modelId);
        }
        return Optional.ofNullable(aliases.get(modelId));
    }

    public Optional<ModelPrice> price(String modelId) {
        return resolve(modelId).map(models::get);
    }

    /** Parses the file and pins the SHA-256 of its exact bytes. */
    public static PricingSnapshot parse(byte[] fileBytes) {
        Map<String, Object> root = MiniJson.parseObject(new String(fileBytes, StandardCharsets.UTF_8));
        Map<String, Object> rawModels = MiniJson.obj(root, "models");
        if (rawModels == null || rawModels.isEmpty()) {
            throw new IllegalArgumentException("models is required");
        }
        Map<String, ModelPrice> models = new LinkedHashMap<>();
        for (String id : rawModels.keySet()) {
            Map<String, Object> p = MiniJson.obj(rawModels, id);
            models.put(id, new ModelPrice(
                    MiniJson.decimal(p, "inputPerMillion"),
                    MiniJson.decimal(p, "cachedInputPerMillion"),
                    MiniJson.decimal(p, "outputPerMillion")));
        }
        Map<String, String> aliases = new LinkedHashMap<>();
        Map<String, Object> rawAliases = MiniJson.obj(root, "aliases");
        if (rawAliases != null) {
            for (String a : rawAliases.keySet()) {
                aliases.put(a, MiniJson.requireStr(rawAliases, a));
            }
        }
        return new PricingSnapshot(
                MiniJson.requireStr(root, "snapshotId"),
                MiniJson.requireStr(root, "effectiveDate"),
                MiniJson.requireStr(root, "retrievedDate"),
                MiniJson.requireStr(root, "tier"),
                MiniJson.strList(root, "sourceUrls"),
                MiniJson.requireStr(root, "currency"),
                models, aliases, sha256(fileBytes));
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void requireDate(String v, String name) {
        if (v == null || !v.matches("\\d{4}-\\d{2}-\\d{2}")) {
            throw new IllegalArgumentException(name + " must be yyyy-MM-dd");
        }
    }

    private static void requireNonNegative(BigDecimal v, String name, boolean nullable) {
        if (v == null) {
            if (!nullable) {
                throw new IllegalArgumentException(name + " is required");
            }
            return;
        }
        if (v.signum() < 0) {
            throw new IllegalArgumentException(name + " must be >= 0");
        }
    }
}
