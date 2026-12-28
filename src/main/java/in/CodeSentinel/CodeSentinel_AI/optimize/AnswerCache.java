package in.CodeSentinel.CodeSentinel_AI.optimize;

import in.CodeSentinel.CodeSentinel_AI.guard.OutputGuard;
import in.CodeSentinel.CodeSentinel_AI.rag.PromptBuilder;
import in.CodeSentinel.CodeSentinel_AI.rag.VectorLiteral;
import in.CodeSentinel.CodeSentinel_AI.rag.api.ChatAnswer;
import in.CodeSentinel.CodeSentinel_AI.rag.api.Citation;
import in.CodeSentinel.CodeSentinel_AI.repos.Repo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Part 10 answer cache for {@code /api/chat} and {@code /api/chat/stream}. Called by RagService only AFTER the
 * Part 9 input guard and the repository ownership check ({@code PermissionFilter.requireIndexedRepo}).
 *
 * <ol>
 *   <li><b>Exact</b> (Redis): key = repository id + indexed commit SHA + {@link QuestionKey#exactHash}. Checked
 *       before the question embedding, so a repeated question costs no OpenAI call and no budget.</li>
 *   <li><b>Semantic</b> (pgvector, V9 {@code answer_cache}): the nearest cached question of the same repository AND
 *       owner AND commit whose guard ({@link QuestionKey#guardHash}: identifiers, numbers, polarity, roles and
 *       relation direction, in order) is equal and whose cosine distance is at most
 *       {@code semantic-max-distance}. Only for questions naming a code identifier
 *       ({@link QuestionKey#semanticEligible}). Checked after the embedding, before retrieval and the model.</li>
 * </ol>
 *
 * <p>What may be stored and served ({@link #acceptable}): a found AND grounded model answer with at least one
 * citation, every citation pointing into this repository at its current indexed commit, and text the Part 9 output
 * guard would not change. The same rule is checked again on every hit (a stale or tampered entry is a miss and is
 * removed), and a hit is re-checked by the output guard, so a hit can never bypass masking. A new index has a new
 * commit SHA, so old answers are never served for new code; {@link #VERSION} is bumped when the answer pipeline
 * changes. The question text is never stored or logged: only its hashes and its embedding.
 *
 * <p>Failures (Redis down, database errors, unreadable entries) are logged by type only and treated as a miss.
 */
@Component
public class  AnswerCache {

    private static final Logger log = LoggerFactory.getLogger(AnswerCache.class);

    /** Bump when the cached payload or the answer pipeline changes so that old entries must not be served. */
    static final String VERSION = "v2";   // Phase H: the payload gained suggestions
    /**
     * Answer-policy fix issues 1 and 10: the prompt version is part of every key (exact) and guard hash (semantic),
     * so answers produced under another system prompt are unreachable and never served. The index fingerprint is
     * the repository's indexed commit SHA, already part of both.
     */
    static final String KEY_PREFIX = "codesentinel:cache:answer:" + VERSION + ":" + PromptBuilder.PROMPT_VERSION + ":";
    private static final Pattern SHA1 = Pattern.compile("^[0-9a-f]{40}$");
    private static final long WARN_INTERVAL_MS = 60_000;

    /** Nearest guard-equal entry of this repository, owner and commit. Parameters: vec, repo, user, sha, guard, vec. */
    static final String SEMANTIC_LOOKUP = """
            SELECT ac.id, ac.answer_json::text AS answer_json, ac.question_embedding <=> ?::vector AS distance
            FROM answer_cache ac
            JOIN repos r ON r.id = ac.repo_id
            WHERE ac.repo_id = ? AND r.user_id = ? AND ac.commit_sha = ? AND ac.guard_hash = ?
              AND ac.expires_at > now()
            ORDER BY ac.question_embedding <=> ?::vector
            LIMIT 1
            """;
    static final String SEMANTIC_HIT = "UPDATE answer_cache SET hits = hits + 1 WHERE id = ?";
    static final String SEMANTIC_DELETE = "DELETE FROM answer_cache WHERE id = ?";
    static final String SEMANTIC_STORE = """
            INSERT INTO answer_cache (repo_id, commit_sha, question_hash, guard_hash, question_embedding,
                                      answer_json, model, expires_at)
            VALUES (?, ?, ?, ?, ?::vector, ?::jsonb, ?, now() + make_interval(secs => ?))
            ON CONFLICT (repo_id, commit_sha, question_hash) DO UPDATE
                SET guard_hash = EXCLUDED.guard_hash, question_embedding = EXCLUDED.question_embedding,
                    answer_json = EXCLUDED.answer_json, model = EXCLUDED.model, expires_at = EXCLUDED.expires_at
            """;
    /** Entries of older commits and expired entries of this repository. */
    static final String SEMANTIC_PRUNE = "DELETE FROM answer_cache WHERE repo_id = ? AND (commit_sha <> ? OR expires_at <= now())";
    /** Keeps the newest {@code max-entries-per-repo} entries of this repository. */
    static final String SEMANTIC_CAP = """
            DELETE FROM answer_cache WHERE id IN (
                SELECT id FROM answer_cache WHERE repo_id = ? ORDER BY created_at DESC, id DESC OFFSET ?)
            """;

    /** What is stored: the final, sanitized answer and its citations; never the question. */
    public record CachedAnswer(String answer, boolean found, boolean grounded, List<Citation> citations,
                               String model, List<String> suggestions) {
        public CachedAnswer {
            citations = citations == null ? List.of() : List.copyOf(citations);
            suggestions = suggestions == null ? List.of() : List.copyOf(suggestions);   // null: written before v2
        }

        /** Without suggestions (payloads and callers that predate Phase H). */
        public CachedAnswer(String answer, boolean found, boolean grounded, List<Citation> citations, String model) {
            this(answer, found, grounded, citations, model, List.of());
        }

        static CachedAnswer of(ChatAnswer a) {
            return new CachedAnswer(a.answer(), a.found(), a.grounded(), a.citations(), a.model(), a.suggestions());
        }
    }

    /** A hit and how it was found ({@link ChatAnswer#BY_CACHE} or {@link ChatAnswer#BY_SEMANTIC_CACHE}). */
    public record Hit(CachedAnswer answer, String answeredBy) {
    }

    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final OptimizationProperties props;
    private final AtomicLong lastWarnMs = new AtomicLong(Long.MIN_VALUE / 2);

    public AnswerCache(StringRedisTemplate redis, JdbcTemplate jdbc, JsonMapper json, OptimizationProperties props) {
        this.redis = redis;
        this.jdbc = jdbc;
        this.json = json;
        this.props = props;
    }

    // ------------------------------------------------------------------ exact (Redis)

    /** The exact-wording answer for this (already authorized) repository at its indexed commit, if any. */
    public Optional<Hit> exact(Repo repo, String question) {
        if (!props.exactCacheOn() || !keyable(repo, question)) {
            return Optional.empty();
        }
        String key = exactKey(repo.getId(), repo.getLastIndexedSha(), question);
        try {
            String value = redis.opsForValue().get(key);
            if (value == null) {
                return Optional.empty();
            }
            CachedAnswer cached = json.readValue(value, CachedAnswer.class);
            if (!acceptable(cached, repo)) {
                redis.delete(key);
                return Optional.empty();
            }
            return Optional.of(new Hit(cached, ChatAnswer.BY_CACHE));
        } catch (RuntimeException e) {
            warn("exact lookup", e);
            return Optional.empty();
        }
    }

    // ------------------------------------------------------------------ semantic (pgvector)

    /** The answer to a question with the same guard and nearly the same meaning, if any. */
    public Optional<Hit> semantic(long userId, Repo repo, String question, float[] vector) {
        if (!props.semanticCacheOn() || vector == null || !keyable(repo, question)
                || !QuestionKey.semanticEligible(question)) {
            return Optional.empty();
        }
        try {
            String literal = VectorLiteral.of(vector);
            List<Map<String, Object>> rows = jdbc.queryForList(SEMANTIC_LOOKUP, literal, repo.getId(), userId,
                    repo.getLastIndexedSha(), semanticGuard(question), literal);
            if (rows.isEmpty()) {
                return Optional.empty();
            }
            Map<String, Object> row = rows.get(0);
            long id = ((Number) row.get("id")).longValue();
            double distance = ((Number) row.get("distance")).doubleValue();
            if (distance > props.cache().semanticMaxDistance()) {
                return Optional.empty();
            }
            CachedAnswer cached = json.readValue((String) row.get("answer_json"), CachedAnswer.class);
            if (!acceptable(cached, repo)) {
                jdbc.update(SEMANTIC_DELETE, id);
                return Optional.empty();
            }
            jdbc.update(SEMANTIC_HIT, id);
            putExact(repo, question, cached);   // the next identical wording skips the embedding
            log.info("Semantic cache hit repoId={} distance={}", repo.getId(), String.format("%.4f", distance));
            return Optional.of(new Hit(cached, ChatAnswer.BY_SEMANTIC_CACHE));
        } catch (RuntimeException e) {
            warn("semantic lookup", e);
            return Optional.empty();
        }
    }

    // ------------------------------------------------------------------ store

    /** Stores a freshly generated answer when it may be cached (never throws). */
    public void store(Repo repo, String question, float[] vector, ChatAnswer answer) {
        if (!props.exactCacheOn() || answer == null || !answer.llmCalled() || !keyable(repo, question)) {
            return;
        }
        CachedAnswer cached = CachedAnswer.of(answer);
        if (!acceptable(cached, repo)) {
            return;
        }
        putExact(repo, question, cached);
        if (!props.semanticCacheOn() || vector == null || !QuestionKey.semanticEligible(question)) {
            return;
        }
        try {
            jdbc.update(SEMANTIC_PRUNE, repo.getId(), repo.getLastIndexedSha());
            jdbc.update(SEMANTIC_STORE, repo.getId(), repo.getLastIndexedSha(), QuestionKey.exactHash(question),
                    semanticGuard(question), VectorLiteral.of(vector), json.writeValueAsString(cached),
                    blankToNull(cached.model()), (double) props.cache().ttl().toSeconds());
            jdbc.update(SEMANTIC_CAP, repo.getId(), props.cache().maxEntriesPerRepo());
        } catch (RuntimeException e) {
            warn("semantic store", e);
        }
    }

    private void putExact(Repo repo, String question, CachedAnswer cached) {
        try {
            Duration ttl = props.cache().ttl();
            redis.opsForValue().set(exactKey(repo.getId(), repo.getLastIndexedSha(), question),
                    json.writeValueAsString(cached), ttl);
        } catch (RuntimeException e) {
            warn("exact store", e);
        }
    }

    // ------------------------------------------------------------------ rules

    /**
     * Whether an answer may be cached and served for this repository: found, grounded, cited, every citation inside
     * this repository at its current commit with unique positive ids, and clean under the Part 9 output guard.
     */
    static boolean acceptable(CachedAnswer a, Repo repo) {
        if (a == null || !a.found() || !a.grounded() || a.answer() == null || a.answer().isBlank()
                || a.citations().isEmpty() || repo == null || !validSha(repo.getLastIndexedSha())
                || repo.getFullName() == null) {
            return false;
        }
        if (OutputGuard.needsSanitizing(a.answer())) {
            return false;
        }
        String prefix = "https://github.com/" + repo.getFullName() + "/blob/" + repo.getLastIndexedSha() + "/";
        Set<Integer> ids = new HashSet<>();
        boolean realFile = false;
        for (Citation c : a.citations()) {
            if (c == null || c.id() < 1 || !ids.add(c.id())) {
                return false;
            }
            // Answer-policy fix issue 4: the generated repository map has no URL; it is allowed, but an answer is
            // only cached when it also cites at least one real file of this repository at this commit.
            if (Citation.isRepositoryMap(c)) {
                continue;
            }
            if (c.url() == null || !c.url().startsWith(prefix) || c.filePath() == null || c.filePath().isBlank()) {
                return false;
            }
            realFile = true;
        }
        return realFile;
    }

    private static boolean keyable(Repo repo, String question) {
        return repo != null && repo.getId() != null && validSha(repo.getLastIndexedSha())
                && question != null && !QuestionKey.normalize(question).isEmpty();
    }

    /** V9 stores lower-case 40-hex SHA-1 commit ids only; anything else is never cached. */
    static boolean validSha(String sha) {
        return sha != null && SHA1.matcher(sha).matches();
    }

    /** The semantic cache's guard hash, bound to the prompt version (rows of another prompt never match). */
    static String semanticGuard(String question) {
        return QuestionKey.sha256(PromptBuilder.PROMPT_VERSION + "|" + QuestionKey.guardHash(question));
    }

    /** Phase K: Redis key pattern of every exact-cache entry of one repository (current prompt version). */
    public static String repoKeyPattern(long repoId) {
        return KEY_PREFIX + repoId + ":*";
    }

    static String exactKey(long repoId, String commitSha, String question) {
        return KEY_PREFIX + repoId + ":" + commitSha + ":" + QuestionKey.exactHash(question);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private void warn(String what, RuntimeException e) {
        long now = System.currentTimeMillis();
        long last = lastWarnMs.get();
        if (now - last >= WARN_INTERVAL_MS && lastWarnMs.compareAndSet(last, now)) {
            // type only: driver messages can carry connection details
            log.warn("Answer cache {} failed ({}); treated as a miss", what, e.getClass().getSimpleName());
        }
    }
}
