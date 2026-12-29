package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.rag.NotFoundGate.Decision;
import in.CodeSentinel.CodeSentinel_AI.rag.NotFoundGate.Reason;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Decision table of the shared not-found gate, plus fixtures whose counts were captured
 * read-only from the real FluxGateShield index on 2026-12-20 (1020 chunks). The live
 * versions of the fixture checks run in RetrievalBenchmarkIT.
 */
class NotFoundGateTest {

    private static final double MAX = 0.80;

    private static RetrievalResult result(int chunks, Double bestDistance, int keywordHits, int identifierHits) {
        List<ScoredChunk> list = new java.util.ArrayList<>();
        for (int i = 0; i < chunks; i++) {
            list.add(new ScoredChunk(new RetrievedChunk(i + 1, "f", "s", "METHOD", 1, 2, "x", "sha"), 0.1, bestDistance, null));
        }
        return new RetrievalResult(list, chunks, keywordHits, bestDistance, identifierHits);
    }

    /** Counts by tsquery string; coverage returned as given. Records how often it was used. */
    static final class Fixture implements NotFoundGate.EvidenceSource {
        final int total;
        final Map<String, Integer> freq = new HashMap<>();
        int coverage;
        List<String> coverageAskedFor;
        final AtomicInteger lookups = new AtomicInteger();

        Fixture(int total) {
            this.total = total;
        }

        Fixture with(String tsQuery, int f) {
            freq.put(tsQuery, f);
            return this;
        }

        Fixture coverage(int c) {
            coverage = c;
            return this;
        }

        @Override public int totalChunks() { lookups.incrementAndGet(); return total; }
        @Override public int literalFrequency(QueryTerms.Literal l) { return freq.getOrDefault(l.tsQuery(), 0); }
        @Override public int wordFrequency(QueryTerms.ContentWord w) { return freq.getOrDefault(w.tsQuery(), 0); }
        @Override public int bestChunkCoverage(List<QueryTerms.ContentWord> words) {
            coverageAskedFor = words.stream().map(QueryTerms.ContentWord::tsQuery).toList();
            return coverage;
        }
    }

    private static Decision decide(RetrievalResult rr, String question, Fixture f) {
        return NotFoundGate.decide(rr, MAX, QueryTerms.of(question), () -> f);
    }

    // ---- R0 - R2: no evidence lookup ---------------------------------------------------------

    @Test
    void noChunksIsNotFound() {
        Fixture f = new Fixture(1000);
        assertThat(decide(result(0, null, 0, 0), "anything at all", f)).isEqualTo(new Decision(true, Reason.NO_CHUNKS));
        assertThat(f.lookups).hasValue(0);
    }

    @Test
    void identifierMatchIsFoundWithoutLookupEvenWhenVectorsAreFar() {
        Fixture f = new Fixture(1000);
        assertThat(decide(result(3, 0.95, 0, 1), "What does Foo.bar do?", f)).isEqualTo(new Decision(false, Reason.IDENTIFIER));
        assertThat(f.lookups).hasValue(0);
    }

    @Test
    void vectorWithinDistanceIsFoundWithoutLookupAndTheBoundaryIsInclusive() {
        Fixture f = new Fixture(1000);
        assertThat(decide(result(3, 0.5, 0, 0), "q words here", f).reason()).isEqualTo(Reason.VECTOR);
        assertThat(decide(result(3, 0.80, 0, 0), "q words here", f)).isEqualTo(new Decision(false, Reason.VECTOR));
        assertThat(f.lookups).hasValue(0);
    }

    // ---- R3 - R5: lookup always reached once R1/R2 do not decide ---------------------------------

    @Test
    void keywordHitsAndVectorCandidatesNeverSkipTheLookupOrCountAsEvidence() {
        Fixture f = new Fixture(1000);       // nothing matches
        Decision d = decide(result(20, 0.85, 20, 0), "How does the payment service refund a credit card charge?", f);
        assertThat(d).isEqualTo(new Decision(true, Reason.NO_STRONG_EVIDENCE));
        assertThat(f.lookups).hasValue(1);
    }

    @Test
    void unknownDistanceEvaluatesR3AndR4() {
        Fixture none = new Fixture(1000);
        assertThat(decide(result(2, null, 5, 0), "Where is BLMOVE used?", none).notFound()).isTrue();
        assertThat(none.lookups).hasValue(1);
        Fixture lit = new Fixture(1000).with("blmove", 2);
        assertThat(decide(result(2, null, 5, 0), "Where is BLMOVE used?", lit).reason()).isEqualTo(Reason.LITERAL);
    }

    @Test
    void literalCountsOnlyWhenAllPartsCoOccurAndAreRare() {
        String q = "Which code reads gateway.cache.max-body-bytes?";
        String allParts = "gateway & cache & max & body & bytes";
        assertThat(decide(result(5, 0.85, 20, 0), q, new Fixture(1000).with(allParts, 5)).reason()).isEqualTo(Reason.LITERAL);
        // parts never together in one chunk (conjunction = 0), although each part alone is frequent
        assertThat(decide(result(5, 0.85, 20, 0), q, new Fixture(1000).with(allParts, 0)
                .with("gateway", 499).with("cache", 40)).notFound()).isTrue();
        // all parts together, but in 30% of chunks: not discriminative
        assertThat(decide(result(5, 0.85, 20, 0), q, new Fixture(1000).with(allParts, 300)).notFound()).isTrue();
        // boundary: exactly 10% still counts
        assertThat(decide(result(5, 0.85, 20, 0), q, new Fixture(1000).with(allParts, 100)).reason()).isEqualTo(Reason.LITERAL);
    }

    @Test
    void aCommonSinglePartLiteralIsNotEvidence() {
        Fixture f = new Fixture(1000).with("blmove", 400);
        assertThat(decide(result(5, 0.85, 20, 0), "Where is BLMOVE used?", f).notFound()).isTrue();
    }

    @Test
    void coverageNeedsTwoSpecificWordsInOneChunkAndHalfOfAllContentWords() {
        String q = "How are refunds reconciled against ledger entries?";   // 4 content words
        Fixture three = new Fixture(1000).with("refund:*", 5).with("reconcil:*", 5).with("ledger:*", 5)
                .with("entri:*", 5).coverage(3);
        assertThat(decide(result(5, 0.85, 20, 0), q, three).reason()).isEqualTo(Reason.COVERAGE);

        Fixture one = new Fixture(1000).with("refund:*", 5).with("reconcil:*", 5).with("ledger:*", 5)
                .with("entri:*", 5).coverage(1);
        assertThat(decide(result(5, 0.85, 20, 0), q, one).notFound()).isTrue();

        // Only one word is specific (others above 10%): it cannot reach M >= 2.
        Fixture common = new Fixture(1000).with("refund:*", 5).with("reconcil:*", 200).with("ledger:*", 300)
                .with("entri:*", 400).coverage(4);
        assertThat(decide(result(5, 0.85, 20, 0), q, common).notFound()).isTrue();
    }

    @Test
    void commonContentWordsStayInTheDenominator() {
        // 5 content words, only 2 specific: they can never reach ceil(0.5 * 5) = 3, so the
        // coverage query is not even issued.
        String five = "How do kangaroo wombat platypus echidna dingo?";
        Fixture f = new Fixture(1000).with("kangaroo:*", 3).with("wombat:*", 3).with("platypu:*", 500)
                .with("echidna:*", 500).with("dingo", 500).coverage(2);
        assertThat(QueryTerms.of(five).contentWords()).hasSize(5);
        assertThat(decide(result(5, 0.85, 20, 0), five, f).notFound()).isTrue();
        assertThat(f.coverageAskedFor).isNull();

        // 6 content words, 3 specific, but only 2 of them share a chunk: M=2 < 3 -> not found.
        String six = "How do kangaroo wombat koala platypus echidna dingo?";
        Fixture g = new Fixture(1000).with("kangaroo:*", 3).with("wombat:*", 3).with("koala", 3)
                .with("platypu:*", 500).with("echidna:*", 500).with("dingo", 500).coverage(2);
        assertThat(QueryTerms.of(six).contentWords()).hasSize(6);
        assertThat(decide(result(5, 0.85, 20, 0), six, g).notFound()).isTrue();
        assertThat(g.coverageAskedFor).containsExactly("kangaroo:*", "wombat:*", "koala");
    }

    @Test
    void aSingleContentWordNeverSatisfiesCoverage() {
        Fixture f = new Fixture(1000).with("resolution:*", 3).coverage(1);
        assertThat(decide(result(5, 0.85, 20, 0), "Explain resolutions", f).notFound()).isTrue();
    }

    @Test
    void missingEvidenceSourceOrEmptyRepositoryIsNotFound() {
        RetrievalResult far = result(5, 0.85, 20, 0);
        assertThat(NotFoundGate.decide(far, MAX, QueryTerms.of("Where is BLMOVE used?"), () -> null).notFound()).isTrue();
        assertThat(NotFoundGate.decide(far, MAX, QueryTerms.of("Where is BLMOVE used?"), null).notFound()).isTrue();
        assertThat(decide(far, "Where is BLMOVE used?", new Fixture(0).with("blmove", 1)).notFound()).isTrue();
    }

    // ---- fixtures from the real index (2026-12-20, 1020 chunks) -------------------------------------

    private static final String PAYMENT = "How does the payment service refund a credit card charge?";
    private static final String ML = "Which machine learning model ranks product recommendations?";
    private static final String VIDEO = "How are video files transcoded into multiple resolutions?";

    private static Fixture paymentCounts() {
        return new Fixture(1020).with("payment:*", 0).with("refund:*", 0).with("credit:*", 0).with("card", 0).with("charge:*", 0);
    }

    private static Fixture mlCounts() {
        return new Fixture(1020).with("machine:*", 0).with("learn:*", 0).with("ranks", 0).with("recommendation:*", 0);
    }

    private static Fixture videoCounts() {
        return new Fixture(1020).with("video", 0).with("transcod:*", 0).with("resolution:*", 3).coverage(1);
    }

    @Test
    void existingOutOfRepoProbesHaveNoKeywordEvidenceAndAreNotFoundAboveTheThreshold() {
        assertThat(decide(result(6, 0.85, 20, 0), PAYMENT, paymentCounts())).isEqualTo(new Decision(true, Reason.NO_STRONG_EVIDENCE));
        assertThat(decide(result(6, 0.85, 20, 0), ML, mlCounts())).isEqualTo(new Decision(true, Reason.NO_STRONG_EVIDENCE));
        assertThat(decide(result(6, 0.85, 6, 0), VIDEO, videoCounts())).isEqualTo(new Decision(true, Reason.NO_STRONG_EVIDENCE));
    }

    /**
     * At their real best distances, payment (0.719) and video (0.752) are below maxDistance=0.80
     * and pass by R2 VECTOR. P1 removes the keyword bypass; making them not-found needs the
     * threshold calibration (P4), which is deliberately not done here.
     */
    @Test
    void existingProbesAtTheirRealDistancesDocumentTheP4Dependency() {
        assertThat(decide(result(6, 0.719, 20, 0), PAYMENT, paymentCounts())).isEqualTo(new Decision(false, Reason.VECTOR));
        assertThat(decide(result(6, 0.815, 20, 0), ML, mlCounts())).isEqualTo(new Decision(true, Reason.NO_STRONG_EVIDENCE));
        assertThat(decide(result(6, 0.752, 6, 0), VIDEO, videoCounts())).isEqualTo(new Decision(false, Reason.VECTOR));
    }

    /**
     * Phase O3: the calibration (P4) is done; application.yml now sets max-distance to 0.70
     * (eval/reports/gate-calibration-2026-12-29.md). The test above still holds at the old provisional 0.80 and is kept
     * as the decision table's reference. At the calibrated value the payment and video probes are refused, because no
     * identifier, literal or coverage evidence rescues them. Caveat: these distances come from FluxGateShield, while the
     * calibration was measured on spring-petclinic.
     */
    @Test
    void atTheCalibratedThresholdThePaymentAndVideoProbesAreRefused() {
        double calibrated = RetrievalBenchmarkIT.ragProperties().maxDistance();
        assertThat(calibrated).isEqualTo(0.70);
        assertThat(NotFoundGate.decide(result(6, 0.719, 20, 0), calibrated, QueryTerms.of(PAYMENT), () -> paymentCounts()))
                .isEqualTo(new Decision(true, Reason.NO_STRONG_EVIDENCE));
        assertThat(NotFoundGate.decide(result(6, 0.752, 6, 0), calibrated, QueryTerms.of(VIDEO), () -> videoCounts()))
                .isEqualTo(new Decision(true, Reason.NO_STRONG_EVIDENCE));
        // the same question well inside the threshold (0.455) still passes by vector distance: only distance changed
        assertThat(NotFoundGate.decide(result(6, 0.455, 20, 0), calibrated, QueryTerms.of(PAYMENT), () -> paymentCounts()))
                .isEqualTo(new Decision(false, Reason.VECTOR));
    }

    @Test
    void legitimateInRepoQuestionsSurviveAFarVectorDistance() {
        assertThat(decide(result(6, 0.85, 20, 1), "What does IdempotencyService.begin do with a reused key?",
                new Fixture(1020)).reason()).isEqualTo(Reason.IDENTIFIER);
        assertThat(decide(result(6, 0.85, 20, 0), "Where is IDEMPOTENCY_MISMATCH thrown?",
                new Fixture(1020).with("idempotency & mismatch", 2).with("thrown:*", 37)).reason()).isEqualTo(Reason.LITERAL);
        assertThat(decide(result(6, 0.85, 20, 0), "Which code reads gateway.cache.max-body-bytes?",
                new Fixture(1020).with("gateway & cache & max & body & bytes", 5)).reason()).isEqualTo(Reason.LITERAL);
        assertThat(decide(result(6, 0.85, 20, 0), "When does the circuit breaker open after consecutive failures?",
                new Fixture(1020).with("circuit:*", 31).with("breaker:*", 30).with("open", 22).with("consecutive:*", 7)
                        .with("failur:*", 71).coverage(5)).reason()).isEqualTo(Reason.COVERAGE);
        assertThat(decide(result(6, 0.85, 20, 0), "How does the bulkhead limit concurrent requests per route?",
                new Fixture(1020).with("bulkhead:*", 15).with("limit", 40).with("concurrent:*", 4).with("route", 341)
                        .coverage(3)).reason()).isEqualTo(Reason.COVERAGE);
    }

    /**
     * Known conservative case, reported rather than tuned: with the provisional values this
     * real in-repo question would be rejected if its vector distance were above 0.80 (6 content
     * words, best single chunk holds 2 specific ones, 3 required). Its real distance is 0.455,
     * so production answers it via R2.
     */
    // ---- answer-policy fix issue 4: overview questions ------------------------------------

    @Test
    void anOverviewQuestionIsNeverStoppedWhenSomethingWasRetrievedAndNeedsNoLookup() {
        Fixture f = new Fixture(1000);
        RetrievalResult far = result(8, 1.2, 0, 0);     // far above any threshold, no identifier, no keyword
        assertThat(NotFoundGate.decide(far, MAX, QueryTerms.of("explain this repo"), () -> f, true))
                .isEqualTo(new Decision(false, Reason.OVERVIEW));
        assertThat(NotFoundGate.decide(result(1, null, 0, 0), MAX, QueryTerms.of("project kya karta hai"), () -> f, true))
                .isEqualTo(new Decision(false, Reason.OVERVIEW));
        assertThat(f.lookups).hasValue(0);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "what is in this repo", "what does this repo contain", "is repo me kya hai?", "isme kya hai",
            "what's inside the project"})
    void wholeRepositoryWordingGetsTheOverviewReason(String question) {
        // Phase H decision 1: the overview flag RagService passes is HybridRetriever.isOverview(question, retrieval)
        boolean overview = HybridRetriever.isOverview(question, question);
        assertThat(overview).as(question).isTrue();
        Fixture f = new Fixture(1000);
        assertThat(NotFoundGate.decide(result(8, 1.2, 0, 0), MAX, QueryTerms.of(question), () -> f, overview))
                .isEqualTo(new Decision(false, Reason.OVERVIEW));
        assertThat(f.lookups).hasValue(0);
    }

    @Test
    void aSpecificQuestionWithWholeLookingWordsIsNotAnOverviewAtTheGate() {
        String question = "what is in the OrderService class";
        assertThat(HybridRetriever.isOverview(question, question)).isFalse();
        assertThat(NotFoundGate.decide(result(0, null, 0, 0), MAX, QueryTerms.of(question), null, false).reason())
                .isNotEqualTo(Reason.OVERVIEW);
    }

    @Test
    void anOverviewQuestionOnAnEmptyIndexIsStillNotFound() {
        assertThat(NotFoundGate.decide(result(0, null, 0, 0), MAX, QueryTerms.of("explain this repo"), null, true))
                .isEqualTo(new Decision(true, Reason.NO_CHUNKS));
    }

    @Test
    void withoutTheOverviewFlagTheGateIsUnchanged() {
        Fixture f = new Fixture(1000);
        assertThat(NotFoundGate.decide(result(8, 1.2, 0, 0), MAX, QueryTerms.of("aaj mausam kaisa hai?"), () -> f, false))
                .isEqualTo(new Decision(true, Reason.NO_STRONG_EVIDENCE));
        assertThat(decide(result(8, 1.2, 0, 0), "aaj mausam kaisa hai?", f))
                .isEqualTo(new Decision(true, Reason.NO_STRONG_EVIDENCE));
    }

    @Test
    void knownConservativeCaseSecretMaskingNeedsTheVectorPath() {
        String q = "How are secrets masked in Redis error messages before logging?";
        Fixture counts = new Fixture(1020).with("secret:*", 19).with("masked:*", 0).with("redis", 48).with("error", 79)
                .with("messag:*", 108).with("logging:*", 1).coverage(2);
        assertThat(decide(result(6, 0.85, 20, 0), q, counts)).isEqualTo(new Decision(true, Reason.NO_STRONG_EVIDENCE));
        assertThat(decide(result(6, 0.455, 20, 0), q, counts)).isEqualTo(new Decision(false, Reason.VECTOR));
    }
}
