package in.CodeSentinel.CodeSentinel_AI.rag;

import in.CodeSentinel.CodeSentinel_AI.rag.trace.CandidateRef;
import in.CodeSentinel.CodeSentinel_AI.rag.trace.TraceTypes.Channel;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure, deterministic fusion of the three retrieval channels into the final top-K (Milestone 2). No I/O: the SQL,
 * the repository / owner filters and the channel sizes stay in {@link HybridRetriever}; this class only orders and
 * selects what those queries returned, so it can be measured offline on recorded channel lists with the exact
 * production code.
 *
 * <ol>
 *   <li><b>Weighted reciprocal rank fusion.</b> A chunk at 0-based rank r of a channel adds {@code w / (rrfK + r + 1)}.
 *       Vector and identifier weights are 1; the keyword weight is {@link RagProperties.Fusion#keywordWeight()}.
 *       With {@link RagProperties.Fusion#keywordRequiresVector()} a keyword match only adds to chunks the vector or
 *       identifier channel also returned (keyword-only chunks never enter the pool).</li>
 *   <li><b>Exact identifier priority</b> (unchanged): unambiguous symbol matches are placed first, capped at half
 *       of final-top-k.</li>
 *   <li><b>Selection.</b> Remaining chunks in fused order (ties keep first-seen order: vector, keyword, identifier).
 *       With {@link RagProperties.Fusion#maxChunksPerFile()} &gt; 0 a first pass keeps at most that many chunks per file
 *       and one chunk per symbol (several windows of one method are near duplicates); with
 *       {@link RagProperties.Fusion#dropRedundantTypeOverview()} a type's overview chunk is skipped when one of its
 *       methods is selected. Skipped chunks back-fill any free slots, so the list is only shorter than final-top-k
 *       when the channels returned fewer chunks.</li>
 * </ol>
 */
final class CandidateFusion {

    /** An identifier matching more distinct symbols than this is ambiguous and is not pinned. */
    static final int MAX_PINNABLE_SYMBOLS = 3;

    /** A vector or keyword candidate; score = cosine distance (vector) or ts_rank_cd (keyword). */
    record Scored(RetrievedChunk chunk, double score) {
    }

    /** An identifier candidate: the identifier from the question it matched and the match rank (1, 2 or 3). */
    record IdentifierMatch(RetrievedChunk chunk, String ident, int matchRank) {
    }

    /** The three channel lists exactly as the SQL returned them (vector sorted by distance). */
    record Channels(List<Scored> vector, List<Scored> keyword, List<IdentifierMatch> identifier) {
        Channels {
            vector = vector == null ? List.of() : vector;
            keyword = keyword == null ? List.of() : keyword;
            identifier = identifier == null ? List.of() : identifier;
        }
    }

    private CandidateFusion() {
    }

    static RetrievalResult fuse(Channels ch, int rrfK, int finalTopK, RagProperties.Fusion settings) {
        return fuse(ch, rrfK, finalTopK, settings, finalTopK);
    }

    /**
     * {@link #fuse(Channels, int, int, RagProperties.Fusion)} returning up to {@code poolLimit} fused chunks instead of
     * {@code finalTopK}: the identifier pin cap still follows {@code finalTopK}. Used by {@link HybridRetriever}, whose
     * excerpt selection ({@link ExcerptSelection}) then merges, caps per file and cuts to final-top-k.
     */
    static RetrievalResult fuse(Channels ch, int rrfK, int finalTopK, RagProperties.Fusion settings, int poolLimit) {
        RagProperties.Fusion s = settings == null ? RagProperties.Fusion.LEGACY : settings;

        Map<Long, Fused> pool = new LinkedHashMap<>();
        for (int i = 0; i < ch.vector().size(); i++) {
            Scored hit = ch.vector().get(i);
            Fused f = pool.computeIfAbsent(hit.chunk().id(), id -> new Fused(hit.chunk()));
            f.score += 1.0 / (rrfK + i + 1);
            f.vectorDistance = hit.score();
        }

        List<RetrievedChunk> identifierChunks = distinctChunks(ch.identifier());
        Set<Long> identifierIds = new HashSet<>();
        identifierChunks.forEach(c -> identifierIds.add(c.id()));

        double keywordWeight = s.keywordWeight();
        for (int i = 0; i < ch.keyword().size(); i++) {
            Scored hit = ch.keyword().get(i);
            long id = hit.chunk().id();
            if (s.keywordRequiresVector() && !pool.containsKey(id) && !identifierIds.contains(id)) {
                continue;       // keyword-only evidence is not enough to enter the final list
            }
            Fused f = pool.computeIfAbsent(id, x -> new Fused(hit.chunk()));
            f.score += keywordWeight / (rrfK + i + 1);
            f.keywordRank = (double) (i + 1);   // ordinal rank, not the ts_rank_cd score
        }

        for (int i = 0; i < identifierChunks.size(); i++) {
            RetrievedChunk c = identifierChunks.get(i);
            Fused f = pool.computeIfAbsent(c.id(), id -> new Fused(c));
            f.score += 1.0 / (rrfK + i + 1);
        }

        List<Long> pinned = pinnedChunkIds(ch.identifier(), finalTopK);
        List<Fused> ordered = new ArrayList<>(pool.size());
        for (Long id : pinned) {
            ordered.add(pool.get(id));
        }
        pool.values().stream()
                .filter(f -> !pinned.contains(f.chunk.id()))
                .sorted(Comparator.comparingDouble((Fused f) -> f.score).reversed())   // stable: first-seen on ties
                .forEach(ordered::add);

        List<Fused> selected = select(ordered, new HashSet<>(pinned), Math.max(finalTopK, poolLimit), s);

        List<ScoredChunk> top = selected.stream()
                .map(f -> new ScoredChunk(f.chunk, f.score, f.vectorDistance, f.keywordRank))
                .toList();
        Double bestDistance = ch.vector().isEmpty() ? null : ch.vector().get(0).score();
        return new RetrievalResult(top, ch.vector().size(), ch.keyword().size(), bestDistance,
                identifierChunks.size(), new ChannelView(ch));
    }

    /** Fused order, optionally diversified; pinned chunks are always kept first and count toward the limits. */
    private static List<Fused> select(List<Fused> ordered, Set<Long> pinned, int k, RagProperties.Fusion s) {
        boolean diversify = s.maxChunksPerFile() > 0;
        if (!diversify && !s.dropRedundantTypeOverview()) {
            return ordered.subList(0, Math.min(k, ordered.size()));
        }
        List<Fused> chosen = new ArrayList<>(k);
        List<Fused> skipped = new ArrayList<>();
        Map<String, Integer> perFile = new HashMap<>();
        Set<String> symbols = new HashSet<>();
        for (Fused f : ordered) {
            if (chosen.size() == k) {
                break;
            }
            boolean isPinned = pinned.contains(f.chunk.id());
            String symbolKey = f.chunk.filePath() + "#" + f.chunk.symbolName();
            boolean overLimit = diversify && perFile.getOrDefault(f.chunk.filePath(), 0) >= s.maxChunksPerFile();
            boolean duplicate = diversify && f.chunk.symbolName() != null && symbols.contains(symbolKey);
            if (!isPinned && (overLimit || duplicate)) {
                skipped.add(f);
                continue;
            }
            chosen.add(f);
            perFile.merge(f.chunk.filePath(), 1, Integer::sum);
            symbols.add(symbolKey);
        }
        if (s.dropRedundantTypeOverview()) {
            // A type overview repeats the signatures of its methods; drop it when a method of that type is chosen.
            List<Fused> redundant = chosen.stream()
                    .filter(f -> !pinned.contains(f.chunk.id()) && isRedundantOverview(f, chosen))
                    .toList();
            chosen.removeAll(redundant);
            skipped.removeIf(f -> isRedundantOverview(f, chosen));
            // continue down the fused order for the freed slots (under the same limits), then back-fill
            for (Fused f : ordered) {
                if (chosen.size() == k) {
                    break;
                }
                if (chosen.contains(f) || redundant.contains(f) || skipped.contains(f) || isRedundantOverview(f, chosen)) {
                    continue;
                }
                chosen.add(f);
            }
        }
        for (Fused f : skipped) {           // back-fill: never return fewer chunks than the channels allow
            if (chosen.size() == k) {
                break;
            }
            if (!chosen.contains(f)) {
                chosen.add(f);
            }
        }
        // keep the fused order among the chosen chunks (pinned first)
        List<Fused> result = new ArrayList<>(chosen.size());
        for (Fused f : ordered) {
            if (chosen.contains(f)) {
                result.add(f);
            }
        }
        return result;
    }

    private static boolean isRedundantOverview(Fused overview, List<Fused> chosen) {
        if (!"TYPE".equals(overview.chunk.chunkType()) || overview.chunk.symbolName() == null) {
            return false;
        }
        String prefix = overview.chunk.symbolName() + ".";
        for (Fused f : chosen) {
            if (f != overview && "METHOD".equals(f.chunk.chunkType()) && f.chunk.symbolName() != null
                    && f.chunk.symbolName().startsWith(prefix)
                    && f.chunk.filePath().equals(overview.chunk.filePath())) {
                return true;
            }
        }
        return false;
    }

    static List<RetrievedChunk> distinctChunks(List<IdentifierMatch> hits) {
        Map<Long, RetrievedChunk> byId = new LinkedHashMap<>();
        for (IdentifierMatch hit : hits) {
            byId.putIfAbsent(hit.chunk().id(), hit.chunk());
        }
        return new ArrayList<>(byId.values());
    }

    /**
     * Chunks to place first: symbol matches (rank 1-2) for identifiers that resolve to at most
     * {@link #MAX_PINNABLE_SYMBOLS} distinct symbols, in SQL order, capped at half of final-top-k so semantic
     * context still fits.
     */
    static List<Long> pinnedChunkIds(List<IdentifierMatch> hits, int finalTopK) {
        Map<String, Set<String>> symbolsPerIdent = new HashMap<>();
        for (IdentifierMatch hit : hits) {
            if (hit.matchRank() <= 2) {
                symbolsPerIdent.computeIfAbsent(hit.ident(), x -> new HashSet<>()).add(hit.chunk().symbolName());
            }
        }
        int cap = Math.max(1, (finalTopK + 1) / 2);
        List<Long> pinned = new ArrayList<>();
        for (IdentifierMatch hit : hits) {
            if (pinned.size() >= cap) {
                break;
            }
            Set<String> symbols = symbolsPerIdent.get(hit.ident());
            if (hit.matchRank() <= 2 && symbols != null && symbols.size() <= MAX_PINNABLE_SYMBOLS
                    && !pinned.contains(hit.chunk().id())) {
                pinned.add(hit.chunk().id());
            }
        }
        return pinned;
    }

    private static final class Fused {
        private final RetrievedChunk chunk;
        private double score;
        private Double vectorDistance;
        private Double keywordRank;

        private Fused(RetrievedChunk chunk) {
            this.chunk = chunk;
        }
    }

    /**
     * Milestone 1 diagnostics: the three channel lists exactly as fusion saw them, mapped to path/line references
     * only when a recording trace asks (nothing is copied on the untraced path). Scores keep their meaning: vector =
     * cosine distance, keyword = ts_rank_cd, identifier = best match rank per distinct chunk.
     */
    record ChannelView(Channels channels) implements RetrievalChannels {

        @Override
        public List<CandidateRef> candidates(Channel channel, int limit) {
            if (channel == null || limit <= 0) {
                return List.of();
            }
            return switch (channel) {
                case VECTOR -> refs(channels.vector(), limit);
                case KEYWORD -> refs(channels.keyword(), limit);
                case IDENTIFIER -> identifierRefs(limit);
            };
        }

        private static List<CandidateRef> refs(List<Scored> hits, int limit) {
            List<CandidateRef> out = new ArrayList<>(Math.min(limit, hits.size()));
            for (Scored hit : hits) {
                if (out.size() == limit) {
                    break;
                }
                CandidateRef ref = ref(hit.chunk(), out.size() + 1, hit.score());
                if (ref != null) {
                    out.add(ref);
                }
            }
            return out;
        }

        private List<CandidateRef> identifierRefs(int limit) {
            Map<Long, Integer> bestRank = new LinkedHashMap<>();
            Map<Long, RetrievedChunk> chunks = new LinkedHashMap<>();
            for (IdentifierMatch hit : channels.identifier()) {
                chunks.putIfAbsent(hit.chunk().id(), hit.chunk());
                bestRank.merge(hit.chunk().id(), hit.matchRank(), Math::min);
            }
            List<CandidateRef> out = new ArrayList<>(Math.min(limit, chunks.size()));
            for (Map.Entry<Long, RetrievedChunk> e : chunks.entrySet()) {
                if (out.size() == limit) {
                    break;
                }
                CandidateRef ref = ref(e.getValue(), out.size() + 1, (double) bestRank.get(e.getKey()));
                if (ref != null) {
                    out.add(ref);
                }
            }
            return out;
        }

        private static CandidateRef ref(RetrievedChunk c, int rank, double score) {
            if (c == null || c.filePath() == null || c.filePath().isBlank()) {
                return null;
            }
            return new CandidateRef(c.filePath(), c.startLine(), c.endLine(), c.symbolName(), rank, score);
        }
    }
}
