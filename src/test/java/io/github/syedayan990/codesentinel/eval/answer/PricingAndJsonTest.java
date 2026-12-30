package io.github.syedayan990.codesentinel.eval.answer;

import io.github.syedayan990.codesentinel.eval.answer.json.MiniJson;
import io.github.syedayan990.codesentinel.eval.answer.pricing.CostCalculator;
import io.github.syedayan990.codesentinel.eval.answer.pricing.CostCalculator.CostResult;
import io.github.syedayan990.codesentinel.eval.answer.pricing.CostCalculator.CostSummary;
import io.github.syedayan990.codesentinel.eval.answer.pricing.PricingSnapshot;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.CallKind;
import io.github.syedayan990.codesentinel.rag.trace.UsageRecord;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Prices in SNAPSHOT are made-up test numbers, not real provider prices. */
class PricingAndJsonTest {

    static final String SNAPSHOT = """
            {"snapshotId":"test-2026-01","effectiveDate":"2026-01-01","retrievedDate":"2026-01-02","tier":"Standard",
             "sourceUrls":["https://example.invalid/prices"],
             "currency":"USD",
             "models":{
               "chat-model-2026-01-01":{"inputPerMillion":2.00,"cachedInputPerMillion":0.50,"outputPerMillion":8.00},
               "chat-nocache-2026":{"inputPerMillion":1,"outputPerMillion":1},
               "embed-model":{"inputPerMillion":0.02,"outputPerMillion":0}},
             "aliases":{"chat-model":"chat-model-2026-01-01"}}
            """;

    static PricingSnapshot parse(String json) {
        return PricingSnapshot.parse(json.getBytes(StandardCharsets.UTF_8));
    }

    private final PricingSnapshot snap = parse(SNAPSHOT);
    private final CostCalculator calc = new CostCalculator(snap);

    private static BigDecimal bd(String s) {
        return new BigDecimal(s);
    }

    @Test
    void chatCostSplitsCachedInput() {
        CostResult r = calc.cost(CallKind.CHAT, "chat-model-2026-01-01", UsageRecord.chat(1000, 500, 200, null));
        // (800 x 2.00 + 200 x 0.50 + 500 x 8.00) / 1e6 = 0.0057
        assertEquals(0, bd("0.0057").compareTo(r.usd()));
    }

    @Test
    void explicitAliasWorksButPrefixNeverMatches() {
        assertTrue(calc.cost(CallKind.CHAT, "chat-model", UsageRecord.chat(1000, 1, 0, null)).known());
        CostResult r = calc.cost(CallKind.CHAT, "chat-model-2026-01-01-preview", UsageRecord.chat(1000, 1, 0, null));
        assertFalse(r.known());
        assertEquals("MODEL_UNPRICED", r.unknownReason());
    }

    @Test
    void unknownStaysUnknown() {
        assertEquals("USAGE_MISSING", calc.cost(CallKind.CHAT, "chat-model", UsageRecord.missing()).unknownReason());
        assertEquals("USAGE_EMPTY_USAGE", calc.cost(CallKind.CHAT, "chat-model", UsageRecord.emptyUsage()).unknownReason());
        assertEquals("MODEL_MISSING", calc.cost(CallKind.CHAT, null, UsageRecord.chat(1, 1, 0, null)).unknownReason());
        CostResult cachedUnknown = calc.cost(CallKind.CHAT, "chat-model", UsageRecord.chat(1000, 500, null, null));
        assertNull(cachedUnknown.usd());
        assertEquals("CACHED_TOKENS_UNKNOWN", cachedUnknown.unknownReason());
        assertEquals(0, bd("0.006").compareTo(cachedUnknown.upperBoundIfUncachedUsd()));
        assertEquals("CACHED_EXCEEDS_INPUT", calc.cost(CallKind.CHAT, "chat-model", UsageRecord.chat(10, 1, 11, null)).unknownReason());
        assertEquals("CACHED_PRICE_MISSING", calc.cost(CallKind.CHAT, "chat-nocache-2026", UsageRecord.chat(10, 1, 5, null)).unknownReason());
        assertTrue(calc.cost(CallKind.CHAT, "chat-nocache-2026", UsageRecord.chat(10, 1, 0, null)).known());
    }

    @Test
    void notApplicableIsZeroBecauseNoCallHappened() {
        assertEquals(0, BigDecimal.ZERO.compareTo(calc.cost(CallKind.CHAT, null, UsageRecord.notApplicable()).usd()));
    }

    @Test
    void embeddingCost() {
        CostResult r = calc.cost(CallKind.EMBEDDING, "embed-model", UsageRecord.embedding(1000));
        assertEquals(0, bd("0.00002").compareTo(r.usd()));
    }

    @Test
    void summaryReportsCoverage() {
        CostSummary s = CostSummary.of(List.of(
                new CostResult(bd("0.01"), null, null),
                new CostResult(null, "USAGE_MISSING", null),
                new CostResult(bd("0.03"), null, null)));
        assertEquals(3, s.total());
        assertEquals(2, s.priced());
        assertEquals(1, s.unknown());
        assertEquals(0, bd("0.04").compareTo(s.pricedSumUsd()));
        assertEquals(0, bd("0.02").compareTo(s.meanPricedUsd()));
        assertNull(CostSummary.of(List.of(new CostResult(null, "X", null))).pricedSumUsd());
    }

    @Test
    void snapshotValidation() {
        assertThrows(IllegalArgumentException.class, () -> parse(SNAPSHOT.replace("\"chat-model\":\"chat-model-2026-01-01\"", "\"chat-model\":\"nope\"")));
        assertThrows(IllegalArgumentException.class, () -> parse(SNAPSHOT.replace("\"inputPerMillion\":2.00", "\"inputPerMillion\":-1")));
        assertThrows(IllegalArgumentException.class, () -> parse(SNAPSHOT.replace("\"USD\"", "\"INR\"")));
        assertThrows(IllegalArgumentException.class, () -> parse(SNAPSHOT.replace("https://example.invalid", "http://example.invalid")));
        assertThrows(IllegalArgumentException.class, () -> parse(SNAPSHOT.replace("\"2026-01-01\",\"retrievedDate\"", "\"Jan 1\",\"retrievedDate\"")));
        assertThrows(IllegalArgumentException.class, () -> parse(SNAPSHOT.replace("\"tier\":\"Standard\",", "")));
    }

    @Test
    void cachedPriceAboveUncachedIsRejectedSoTheUpperBoundCannotUnderestimate() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> parse(SNAPSHOT.replace("\"cachedInputPerMillion\":0.50", "\"cachedInputPerMillion\":2.50")));
        assertTrue(e.getMessage().contains("cachedInputPerMillion"));
    }

    @Test
    void sameIdWithChangedContentHasADifferentIdentity() {
        PricingSnapshot edited = parse(SNAPSHOT.replace("\"outputPerMillion\":8.00", "\"outputPerMillion\":9.00"));
        assertEquals(snap.snapshotId(), edited.snapshotId());
        assertNotEquals(snap.contentSha256(), edited.contentSha256());
    }

    @Test
    void templateCannotBeUsedByAccident() throws Exception {
        byte[] template = Files.readAllBytes(Path.of("eval/pricing/openai-TEMPLATE.json"));
        assertThrows(IllegalArgumentException.class, () -> PricingSnapshot.parse(template));
    }

    @Test
    void shippedSnapshotPricesTheConfiguredModelsAndItsDocumentedSnapshotOnly() throws Exception {
        PricingSnapshot real = PricingSnapshot.parse(Files.readAllBytes(Path.of("eval/pricing/openai-2026-12-20.json")));
        assertEquals("Standard", real.tier());
        assertEquals(0, bd("0.75").compareTo(real.price("gpt-5.4-mini").orElseThrow().inputPerMillion()));
        assertEquals(0, bd("0.075").compareTo(real.price("gpt-5.4-mini").orElseThrow().cachedInputPerMillion()));
        assertEquals(0, bd("4.50").compareTo(real.price("gpt-5.4-mini").orElseThrow().outputPerMillion()));
        assertEquals(0, bd("0.02").compareTo(real.price("text-embedding-3-small").orElseThrow().inputPerMillion()));
        assertTrue(real.price("gpt-5.4-mini-2026-03-17").isPresent());
        assertTrue(real.price("gpt-5.4-mini-2026-09-01").isEmpty());
        assertTrue(real.price("gpt-5.4").isEmpty());
        assertTrue(real.sourceUrls().stream().allMatch(u -> u.startsWith("https://developers.openai.com/")));
    }

    @Test
    void snapshot20261226PricesNanoAndItsDatedSnapshotAndKeepsMiniAndEmbedding() throws Exception {
        byte[] bytes = Files.readAllBytes(Path.of("eval/pricing/openai-2026-12-26.json"));
        PricingSnapshot s = PricingSnapshot.parse(bytes);

        assertEquals("openai-standard-2026-12-26", s.snapshotId());
        assertEquals("2026-12-26", s.effectiveDate());
        assertEquals("2026-12-26", s.retrievedDate());
        assertEquals("Standard", s.tier());
        assertTrue(s.sourceUrls().contains("https://developers.openai.com/api/docs/models/gpt-5.4-nano"));

        // gpt-5.4-nano base id
        PricingSnapshot.ModelPrice nano = s.price("gpt-5.4-nano").orElseThrow();
        assertEquals(0, bd("0.20").compareTo(nano.inputPerMillion()));
        assertEquals(0, bd("0.02").compareTo(nano.cachedInputPerMillion()));
        assertEquals(0, bd("1.25").compareTo(nano.outputPerMillion()));

        // the dated snapshot resolves through its explicit alias, to the same rates
        assertEquals("gpt-5.4-nano", s.resolve("gpt-5.4-nano-2026-03-17").orElseThrow());
        assertEquals(nano, s.price("gpt-5.4-nano-2026-03-17").orElseThrow());
        assertTrue(s.price("gpt-5.4-nano-2026-09-01").isEmpty());          // no prefix / fuzzy matching

        // carried over unchanged from 2026-12-20
        PricingSnapshot old = PricingSnapshot.parse(Files.readAllBytes(Path.of("eval/pricing/openai-2026-12-20.json")));
        assertEquals(old.price("gpt-5.4-mini").orElseThrow(), s.price("gpt-5.4-mini").orElseThrow());
        assertEquals(old.price("text-embedding-3-small").orElseThrow(), s.price("text-embedding-3-small").orElseThrow());
        assertEquals("gpt-5.4-mini", s.resolve("gpt-5.4-mini-2026-03-17").orElseThrow());
        assertTrue(s.price("gpt-5.4").isEmpty());

        // a different file is a different snapshot identity; the deprecation is documented in the note
        assertNotEquals(old.contentSha256(), s.contentSha256());
        assertTrue(new String(bytes, java.nio.charset.StandardCharsets.UTF_8).contains("DEPRECATED"));
    }

    @Test
    void miniJsonRoundTripAndStrictness() {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("s", "quote\" back\\ nl\n tab\t uni  é");
        m.put("n", 12);
        m.put("d", bd("0.0000001"));
        m.put("b", true);
        m.put("z", null);
        m.put("l", List.of("a", 1));
        String json = MiniJson.write(m);
        assertFalse(json.contains("\n"));
        Map<String, Object> back = MiniJson.parseObject(json);
        assertEquals(m.get("s"), back.get("s"));
        assertEquals(bd("12"), back.get("n"));
        assertEquals(0, bd("0.0000001").compareTo((BigDecimal) back.get("d")));
        assertNull(back.get("z"));
        assertThrows(IllegalArgumentException.class, () -> MiniJson.parse("{\"a\":1,\"a\":2}"));
        assertThrows(IllegalArgumentException.class, () -> MiniJson.parse("{\"a\":1} x"));
        assertThrows(IllegalArgumentException.class, () -> MiniJson.parse("{\"a\":"));
        assertThrows(IllegalArgumentException.class, () -> MiniJson.write(Map.of("x", Double.NaN)));
    }
}
