package in.CodeSentinel.CodeSentinel_AI.rag;

import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * The pre-LLM not-found decision, shared by {@link RagService} (both chat endpoints) and
 * the retrieval benchmark so they cannot drift. Rules, first match wins:
 *
 * <ol start="0">
 *   <li>R0 no chunks retrieved: NOT_FOUND.</li>
 *   <li>R1 exact identifier match: FOUND (no evidence lookup).</li>
 *   <li>R2 best vector distance known and {@code <= maxDistance}: FOUND (no evidence lookup).</li>
 *   <li>R3 otherwise (distance above the threshold or unknown, regardless of keyword hits or
 *       vector candidates): a literal whose parts all co-occur in one chunk, in at most
 *       {@link #SPECIFIC_MAX_FRACTION} of the repository's chunks: FOUND.</li>
 *   <li>R4 coverage: the question has {@link #MIN_CONTENT_WORDS}+ content words, and one chunk
 *       contains at least {@link #MIN_COVERED_WORDS} specific content words (each in at most
 *       {@link #SPECIFIC_MAX_FRACTION} of chunks) making up at least
 *       {@link #COVERAGE_MIN_FRACTION} of all the question's content words: FOUND.</li>
 *   <li>R5 otherwise: NOT_FOUND.</li>
 * </ol>
 *
 * <p>Raw keyword hit counts are never evidence: an OR-of-prefix keyword query matches
 * almost anything through one generic word.
 *
 * <p>The numeric constants are provisional; they may only be changed from TUNE-split
 * benchmark results and are part of the benchmark fingerprint.
 */
public final class NotFoundGate {

    static final double SPECIFIC_MAX_FRACTION = 0.10;
    static final double COVERAGE_MIN_FRACTION = 0.50;
    static final int MIN_COVERED_WORDS = 2;
    static final int MIN_CONTENT_WORDS = 2;

    public enum Reason {
        NO_CHUNKS, IDENTIFIER, VECTOR, LITERAL, COVERAGE, NO_STRONG_EVIDENCE,
        /** Answer-policy fix issue 4: an overview question ({@link QuestionIntent}) on a repository with chunks. */
        OVERVIEW
    }

    public record Decision(boolean notFound, Reason reason) {

        static Decision found(Reason reason) {
            return new Decision(false, reason);
        }

        static Decision notFound(Reason reason) {
            return new Decision(true, reason);
        }
    }

    /**
     * Repository-scoped counts for R3/R4. Every implementation must restrict counting to the
     * authorized repository and owner; {@link HybridRetriever#evidenceSource} does.
     */
    interface EvidenceSource {

        /** Indexed chunks of the authorized repository. */
        int totalChunks();

        /** Chunks containing every part of the literal. */
        int literalFrequency(QueryTerms.Literal literal);

        /** Chunks matching the content word. */
        int wordFrequency(QueryTerms.ContentWord word);

        /** Highest number of the given words that occur together in a single chunk. */
        int bestChunkCoverage(List<QueryTerms.ContentWord> words);
    }

    private NotFoundGate() {
    }

    /**
     * @param evidence supplies the repository-scoped counts; only invoked when R1 and R2 do not
     *                 decide. A null supplier or a null source counts as "no evidence".
     */
    static Decision decide(RetrievalResult rr, double maxDistance, QueryTerms terms,
                           Supplier<EvidenceSource> evidence) {
        return decide(rr, maxDistance, terms, evidence, false);
    }

    /**
     * As {@link #decide(RetrievalResult, double, QueryTerms, Supplier)}, and an overview question is never stopped
     * when anything was retrieved (R0.5, before the distance threshold): it is answered from the repository map and
     * the README / application / build / config excerpts.
     */
    static Decision decide(RetrievalResult rr, double maxDistance, QueryTerms terms,
                           Supplier<EvidenceSource> evidence, boolean overview) {

        if (rr.chunks().isEmpty()) {
            return Decision.notFound(Reason.NO_CHUNKS);
        }
        if (overview) {
            return Decision.found(Reason.OVERVIEW);
        }
        if (rr.identifierHits() > 0) {
            return Decision.found(Reason.IDENTIFIER);
        }
        if (rr.bestDistance() != null && rr.bestDistance() <= maxDistance) {
            return Decision.found(Reason.VECTOR);
        }

        // Distance above the threshold or unknown: keyword hits and vector candidates do not matter here.
        EvidenceSource source = evidence == null ? null : evidence.get();
        if (source == null || terms == null) {
            return Decision.notFound(Reason.NO_STRONG_EVIDENCE);
        }
        int total = source.totalChunks();
        if (total <= 0) {
            return Decision.notFound(Reason.NO_STRONG_EVIDENCE);
        }

        // R3: rare literal whose parts co-occur in one chunk. A part's own frequency is irrelevant.
        for (QueryTerms.Literal literal : terms.literals()) {
            int f = source.literalFrequency(literal);
            if (f >= 1 && isSpecific(f, total)) {
                return Decision.found(Reason.LITERAL);
            }
        }

        // R4: coverage of the question's content words by one chunk.
        List<QueryTerms.ContentWord> words = terms.contentWords();
        int d = words.size();
        if (d >= MIN_CONTENT_WORDS) {
            List<QueryTerms.ContentWord> specific = words.stream()
                    .filter(w -> {
                        int f = source.wordFrequency(w);
                        return f >= 1 && isSpecific(f, total);
                    })
                    .toList();
            int needed = Math.max(MIN_COVERED_WORDS, (int) Math.ceil(COVERAGE_MIN_FRACTION * d));
            if (specific.size() >= needed && source.bestChunkCoverage(specific) >= needed) {
                return Decision.found(Reason.COVERAGE);
            }
        }

        return Decision.notFound(Reason.NO_STRONG_EVIDENCE);
    }

    static boolean isSpecific(int frequency, int total) {
        return frequency <= SPECIFIC_MAX_FRACTION * total;
    }

    /** Stable description of the gate parameters (benchmark fingerprint input). */
    static String parametersDescription() {
        return String.format(Locale.ROOT, "gate-v2-overview|specificMax=%s|coverageMin=%s|minCovered=%d|minContent=%d|%s",
                SPECIFIC_MAX_FRACTION, COVERAGE_MIN_FRACTION, MIN_COVERED_WORDS, MIN_CONTENT_WORDS,
                QueryTerms.rulesDescription());
    }
}
