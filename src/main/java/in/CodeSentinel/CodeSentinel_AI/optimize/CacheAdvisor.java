package in.CodeSentinel.CodeSentinel_AI.optimize;

import in.CodeSentinel.CodeSentinel_AI.rag.api.ChatAnswer;
import in.CodeSentinel.CodeSentinel_AI.repos.Repo;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.Optional;

/**
 * Answer cache for {@code /api/chat} and {@code /api/chat/stream} (Part 10), as seen from the optimize package.
 *
 * <p>This is NOT a second cache: it has no Redis keys, SQL or payload of its own. Every operation goes to
 * {@link AnswerCache}, so all of its safeguards apply unchanged:
 * <ul>
 *   <li><b>Exact</b> (Redis): repository id + indexed commit SHA + {@link QuestionKey#exactHash}; a hit is re-validated
 *       against the repository and its current commit.</li>
 *   <li><b>Semantic</b> (pgvector, V9 {@code answer_cache}): same repository AND owner AND commit, equal
 *       {@link QuestionKey#guardHash}, distance at most {@code semantic-max-distance}, and only for questions naming a
 *       code identifier ({@link QuestionKey#semanticEligible}).</li>
 *   <li><b>Store</b>: only found, grounded, cited answers whose citations all point into this repository at its
 *       indexed commit and that the Part 9 output guard would not change. The question text is never stored.</li>
 * </ul>
 * Like AnswerCache, call it only AFTER the input guard and the repository ownership check. Failures are a miss.
 */
@Component
public class CacheAdvisor {

    private final AnswerCache cache;

    public CacheAdvisor(AnswerCache cache) {
        this.cache = Objects.requireNonNull(cache, "cache");
    }

    // ------------------------------------------------------------------ exact (Redis)

    /** The exact-wording answer for this (already authorized) repository at its indexed commit, if any. */
    public Optional<AnswerCache.Hit> exact(Repo repo, String question) {
        return cache.exact(repo, question);
    }

    // ------------------------------------------------------------------ semantic (pgvector)

    /** The answer to a question with the same guard and nearly the same meaning, for this owner, if any. */
    public Optional<AnswerCache.Hit> semantic(long userId, Repo repo, String question, float[] vector) {
        return cache.semantic(userId, repo, question, vector);
    }

    // ------------------------------------------------------------------ store

    /** Stores a freshly generated answer when it may be cached (no-op otherwise; never throws). */
    public void store(Repo repo, String question, float[] vector, ChatAnswer answer) {
        cache.store(repo, question, vector, answer);
    }
}
