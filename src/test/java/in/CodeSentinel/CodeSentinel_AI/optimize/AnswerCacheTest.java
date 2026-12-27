package in.CodeSentinel.CodeSentinel_AI.optimize;

import in.CodeSentinel.CodeSentinel_AI.rag.api.ChatAnswer;
import in.CodeSentinel.CodeSentinel_AI.rag.api.Citation;
import in.CodeSentinel.CodeSentinel_AI.rag.api.RetrievalStats;
import in.CodeSentinel.CodeSentinel_AI.repos.Repo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Part 10: {@link AnswerCache} rules with an in-memory Redis stand-in and a mocked database. No network. */
class AnswerCacheTest {

    static final String SHA = "0123456789abcdef0123456789abcdef01234567";
    static final String OTHER_SHA = "fedcba9876543210fedcba9876543210fedcba98";
    private static final String QUESTION = "What does OwnerController.processFindForm return?";

    private final Map<String, String> store = new HashMap<>();
    private StringRedisTemplate redis;
    private ValueOperations<String, String> ops;
    private JdbcTemplate jdbc;

    static Repo repo(long id, long owner, String sha) {
        Repo r = new Repo(owner, 555L, "octo/shop", "main", false);
        ReflectionTestUtils.setField(r, "id", id);
        if (sha != null) {
            r.markReady(sha);
        }
        return r;
    }

    static Citation citation(int id, String sha) {
        return Citation.of(id, "octo/shop", sha, "src/main/java/OwnerController.java", 10, 40,
                "OwnerController.processFindForm");
    }

    static ChatAnswer answer(boolean found, boolean grounded, List<Citation> citations, String text) {
        return new ChatAnswer(text, found, grounded, citations, true, "gpt-test", null,
                new RetrievalStats(2, 1, 2, 0.2), 5);
    }

    static ChatAnswer good() {
        return answer(true, true, List.of(citation(1, SHA)), "It returns the owners list view [1].");
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(i -> store.get((String) i.getArgument(0)));
        doAnswer(i -> store.put(i.getArgument(0), i.getArgument(1))).when(ops)
                .set(anyString(), anyString(), any(Duration.class));
        when(redis.delete(anyString())).thenAnswer(i -> store.remove((String) i.getArgument(0)) != null);
        jdbc = mock(JdbcTemplate.class);
    }

    private AnswerCache cache(boolean exact, boolean semantic) {
        return new AnswerCache(redis, jdbc, JsonMapper.builder().build(), new OptimizationProperties(true,
                new OptimizationProperties.Cache(exact, semantic, null, null, null, null), null, null, null));
    }

    // ------------------------------------------------------------------ what may be cached

    @Test
    void onlyFoundGroundedCitedCleanAnswersForThisRepositoryAndCommitAreAcceptable() {
        Repo repo = repo(10, 7, SHA);
        assertThat(AnswerCache.acceptable(AnswerCache.CachedAnswer.of(good()), repo)).isTrue();

        // ungrounded, not found, uncited, blank
        assertThat(AnswerCache.acceptable(AnswerCache.CachedAnswer.of(answer(true, false, List.of(citation(1, SHA)),
                "x [1]")), repo)).isFalse();
        assertThat(AnswerCache.acceptable(AnswerCache.CachedAnswer.of(answer(false, true, List.of(citation(1, SHA)),
                ChatAnswer.NOT_FOUND_MESSAGE)), repo)).isFalse();
        assertThat(AnswerCache.acceptable(AnswerCache.CachedAnswer.of(answer(true, true, List.of(), "x")), repo))
                .isFalse();
        assertThat(AnswerCache.acceptable(AnswerCache.CachedAnswer.of(answer(true, true, List.of(citation(1, SHA)),
                " ")), repo)).isFalse();
        // a citation of another commit or another repository, or a duplicate id
        assertThat(AnswerCache.acceptable(AnswerCache.CachedAnswer.of(answer(true, true,
                List.of(citation(1, OTHER_SHA)), "x [1]")), repo)).isFalse();
        assertThat(AnswerCache.acceptable(AnswerCache.CachedAnswer.of(answer(true, true, List.of(Citation.of(1,
                "evil/repo", SHA, "a.java", 1, 2, "A")), "x [1]")), repo)).isFalse();
        assertThat(AnswerCache.acceptable(AnswerCache.CachedAnswer.of(answer(true, true,
                List.of(citation(1, SHA), citation(1, SHA)), "x [1]")), repo)).isFalse();
        // text the Part 9 output guard would still change (an external image)
        assertThat(AnswerCache.acceptable(AnswerCache.CachedAnswer.of(answer(true, true, List.of(citation(1, SHA)),
                "See [1]. ![x](https://evil.example/c?d=1)")), repo)).isFalse();
        // a repository whose indexed commit is not a lower-case SHA-1
        assertThat(AnswerCache.acceptable(AnswerCache.CachedAnswer.of(good()), repo(10, 7, SHA.toUpperCase())))
                .isFalse();
        assertThat(AnswerCache.acceptable(AnswerCache.CachedAnswer.of(good()), repo(10, 7, null))).isFalse();
    }

    // ------------------------------------------------------------------ exact cache

    @Test
    void aStoredAnswerIsServedForTheSameWordingAtTheSameCommitOnly() {
        AnswerCache cache = cache(true, false);
        Repo repo = repo(10, 7, SHA);
        cache.store(repo, QUESTION, null, good());

        assertThat(cache.exact(repo, "  what does OwnerController.processFindForm return  ")).hasValueSatisfying(h -> {
            assertThat(h.answeredBy()).isEqualTo(ChatAnswer.BY_CACHE);
            assertThat(h.answer().answer()).isEqualTo(good().answer());
            assertThat(h.answer().citations()).isEqualTo(good().citations());
            assertThat(h.answer().grounded()).isTrue();
        });
        assertThat(cache.exact(repo(10, 7, OTHER_SHA), QUESTION)).isEmpty();      // new index = new key
        assertThat(cache.exact(repo(11, 7, SHA), QUESTION)).isEmpty();            // another repository
        assertThat(cache.exact(repo, "What does OwnerController.processFindForm render?")).isEmpty();
        assertThat(store.keySet()).singleElement().satisfies(k -> {
            // answer-policy fix: the prompt version is part of the key
            assertThat(k).startsWith("codesentinel:cache:answer:v2:answer-policy-v5:10:" + SHA + ":");   // Phase H: payload v2, prompt v3
            assertThat(k).doesNotContainIgnoringCase("processfindform");          // never the question text
        });
    }

    @Test
    void ungroundedOrNotFoundAnswersAreNeverStored() {
        AnswerCache cache = cache(true, true);
        Repo repo = repo(10, 7, SHA);
        cache.store(repo, QUESTION, new float[1536], answer(true, false, List.of(citation(1, SHA)), "x [1]"));
        cache.store(repo, QUESTION, new float[1536], answer(false, false, List.of(), ChatAnswer.NOT_FOUND_MESSAGE));
        cache.store(repo, QUESTION, new float[1536], new ChatAnswer("x [1]", true, true, List.of(citation(1, SHA)),
                false, null, null, null, 1, ChatAnswer.BY_CACHE));                // not a model answer
        assertThat(store).isEmpty();
        verifyNoInteractions(jdbc);
    }

    @Test
    void aTamperedOrStaleEntryIsAMissAndIsRemoved() {
        AnswerCache cache = cache(true, false);
        Repo repo = repo(10, 7, SHA);
        String key = AnswerCache.exactKey(10, SHA, QUESTION);
        store.put(key, "{\"answer\":\"Leaked [1]. ![x](https://evil.example/c)\",\"found\":true,\"grounded\":true,"
                + "\"citations\":[" + JsonMapper.builder().build().writeValueAsString(citation(1, SHA)) + "],\"model\":null}");
        assertThat(cache.exact(repo, QUESTION)).isEmpty();
        assertThat(store).doesNotContainKey(key);

        store.put(key, "not json");
        assertThat(cache.exact(repo, QUESTION)).isEmpty();                         // unreadable: a miss, no error
    }

    @Test
    void redisFailureIsACacheMissAndNeverAnError() {
        AnswerCache cache = cache(true, false);
        Repo repo = repo(10, 7, SHA);
        when(ops.get(anyString())).thenThrow(new RedisConnectionFailureException("down"));
        doThrow(new RedisConnectionFailureException("down")).when(ops).set(anyString(), anyString(), any(Duration.class));

        assertThat(cache.exact(repo, QUESTION)).isEmpty();
        cache.store(repo, QUESTION, null, good());                                 // no exception
    }

    @Test
    void withTheCacheOffNothingIsReadOrWritten() {
        AnswerCache off = new AnswerCache(redis, jdbc, JsonMapper.builder().build(), OptimizationProperties.disabled());
        Repo repo = repo(10, 7, SHA);
        off.store(repo, QUESTION, new float[1536], good());
        assertThat(off.exact(repo, QUESTION)).isEmpty();
        assertThat(off.semantic(7, repo, QUESTION, new float[1536])).isEmpty();
        verifyNoInteractions(redis, jdbc);
    }

    // ------------------------------------------------------------------ semantic cache

    @Test
    void questionsWithoutAnIdentifierNeverTouchTheSemanticCache() {
        AnswerCache cache = cache(true, true);
        Repo repo = repo(10, 7, SHA);
        cache.store(repo, "how does login work", new float[1536], good());
        assertThat(cache.semantic(7, repo, "how does logout work", new float[1536])).isEmpty();
        verifyNoInteractions(jdbc);
        assertThat(store).hasSize(1);                                              // the exact cache still works
    }

    @Test
    void theSemanticLookupFiltersByOwnerAndGuard() {
        AnswerCache cache = cache(true, true);
        Repo repo = repo(10, 7, SHA);
        when(jdbc.queryForList(eq(AnswerCache.SEMANTIC_LOOKUP), any(Object[].class))).thenReturn(List.of());

        assertThat(cache.semantic(7, repo, QUESTION, new float[1536])).isEmpty();

        Object[] args = org.mockito.Mockito.mockingDetails(jdbc).getInvocations().iterator().next().getRawArguments();
        assertThat(args[0]).isEqualTo(AnswerCache.SEMANTIC_LOOKUP);
        Object[] params = args.length == 2 && args[1] instanceof Object[] a ? a
                : java.util.Arrays.copyOfRange(args, 1, args.length);
        // vector, repo, OWNER, commit, GUARD, vector
        assertThat(params).hasSize(6);
        assertThat(params[1]).isEqualTo(10L);
        assertThat(params[2]).isEqualTo(7L);
        assertThat(params[3]).isEqualTo(SHA);
        // answer-policy fix: the guard is bound to the prompt version (was the bare QuestionKey.guardHash)
        assertThat(params[4]).isEqualTo(AnswerCache.semanticGuard(QUESTION))
                .isNotEqualTo(QuestionKey.guardHash(QUESTION));
        assertThat(AnswerCache.SEMANTIC_LOOKUP).contains("r.user_id = ?").contains("ac.guard_hash = ?")
                .contains("ac.expires_at > now()");
        verify(redis, never()).delete(anyString());
        // and the exact key carries the prompt version too, so answers of the old prompt are unreachable
        assertThat(AnswerCache.exactKey(10, SHA, QUESTION)).contains(":v2:answer-policy-v5:");   // Phase H
    }

    // ------------------------------------------------------------------ Phase H: suggestions in the payload

    @Test
    void cachedAnswersKeepTheirSuggestionsAndOlderPayloadsStillRead() {
        tools.jackson.databind.json.JsonMapper mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        in.CodeSentinel.CodeSentinel_AI.rag.api.ChatAnswer answer = new in.CodeSentinel.CodeSentinel_AI.rag.api.ChatAnswer(
                "A [1].", true, true, List.of(), true, "m", null, null, 5, null, false,
                List.of("How does `A` work?", "Explain the architecture of this project"));
        AnswerCache.CachedAnswer cached = AnswerCache.CachedAnswer.of(answer);
        assertThat(cached.suggestions()).containsExactly("How does `A` work?", "Explain the architecture of this project");
        assertThat(mapper.readValue(mapper.writeValueAsString(cached), AnswerCache.CachedAnswer.class)).isEqualTo(cached);

        AnswerCache.CachedAnswer v1 = mapper.readValue(
                "{\"answer\":\"A [1].\",\"found\":true,\"grounded\":true,\"citations\":[],\"model\":\"m\"}",
                AnswerCache.CachedAnswer.class);
        assertThat(v1.suggestions()).as("a v1 payload (no suggestions) reads as none").isEmpty();
        assertThat(AnswerCache.VERSION).isEqualTo("v2");
    }
}
