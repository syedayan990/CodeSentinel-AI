package io.github.syedayan990.codesentinel.eval.answer.pricing;

import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.CallKind;
import io.github.syedayan990.codesentinel.rag.trace.UsageRecord;
import io.github.syedayan990.codesentinel.rag.trace.UsageStatus;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.List;
import java.util.Optional;

/**
 * Estimated cost of one logical call. Any gap (usage, model price, cached split) gives
 * UNKNOWN with a reason; nothing is ever turned into zero.
 */
public final class CostCalculator {

    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);
    private static final int SCALE = 10;

    // Call kinds are shared with the trace: rag.trace.TraceTypes.CallKind.

    /** usd == null means UNKNOWN; then unknownReason is set. */
    public record CostResult(BigDecimal usd, String unknownReason, BigDecimal upperBoundIfUncachedUsd) {
        public boolean known() { return usd != null; }

        static CostResult unknown(String reason) { return new CostResult(null, reason, null); }
    }

    private final PricingSnapshot snapshot;

    public CostCalculator(PricingSnapshot snapshot) {
        this.snapshot = snapshot;
    }

    public CostResult cost(CallKind kind, String responseModel, UsageRecord usage) {
        if (usage == null) {
            return CostResult.unknown("USAGE_NULL");
        }
        if (usage.status() == UsageStatus.NOT_APPLICABLE) {
            return new CostResult(BigDecimal.ZERO.setScale(SCALE), null, null); // no call happened
        }
        if (usage.status() != UsageStatus.REPORTED) {
            return CostResult.unknown("USAGE_" + usage.status());
        }
        Optional<PricingSnapshot.ModelPrice> price = snapshot.price(responseModel);
        if (responseModel == null) {
            return CostResult.unknown("MODEL_MISSING");
        }
        if (price.isEmpty()) {
            return CostResult.unknown("MODEL_UNPRICED");
        }
        PricingSnapshot.ModelPrice p = price.get();
        BigDecimal input = BigDecimal.valueOf(usage.inputTokens());

        if (kind == CallKind.EMBEDDING) {
            return new CostResult(perMillion(input, p.inputPerMillion()), null, null);
        }

        BigDecimal output = BigDecimal.valueOf(usage.outputTokens());
        BigDecimal outputCost = perMillion(output, p.outputPerMillion());
        BigDecimal upperBound = perMillion(input, p.inputPerMillion()).add(outputCost);

        Integer cached = usage.cachedInputTokens();
        if (cached == null) {
            return new CostResult(null, "CACHED_TOKENS_UNKNOWN", upperBound.setScale(SCALE, RoundingMode.HALF_UP));
        }
        if (cached > usage.inputTokens()) {
            return CostResult.unknown("CACHED_EXCEEDS_INPUT");
        }
        if (cached > 0 && p.cachedInputPerMillion() == null) {
            return new CostResult(null, "CACHED_PRICE_MISSING", upperBound.setScale(SCALE, RoundingMode.HALF_UP));
        }
        BigDecimal cachedTokens = BigDecimal.valueOf(cached);
        BigDecimal uncached = input.subtract(cachedTokens);
        BigDecimal total = perMillion(uncached, p.inputPerMillion())
                .add(cached == 0 ? BigDecimal.ZERO : perMillion(cachedTokens, p.cachedInputPerMillion()))
                .add(outputCost);
        return new CostResult(total.setScale(SCALE, RoundingMode.HALF_UP), null, null);
    }

    private static BigDecimal perMillion(BigDecimal tokens, BigDecimal pricePerMillion) {
        return tokens.multiply(pricePerMillion).divide(MILLION, MathContext.DECIMAL128);
    }

    /** Coverage-aware total: the sum is over priced results only, and says how many those are. */
    public record CostSummary(int total, int priced, int unknown, BigDecimal pricedSumUsd, BigDecimal meanPricedUsd) {
        public static CostSummary of(List<CostResult> results) {
            BigDecimal sum = BigDecimal.ZERO;
            int priced = 0;
            for (CostResult r : results) {
                if (r.known()) {
                    sum = sum.add(r.usd());
                    priced++;
                }
            }
            BigDecimal mean = priced == 0 ? null : sum.divide(BigDecimal.valueOf(priced), SCALE, RoundingMode.HALF_UP);
            return new CostSummary(results.size(), priced, results.size() - priced,
                    priced == 0 ? null : sum.setScale(SCALE, RoundingMode.HALF_UP), mean);
        }
    }
}
