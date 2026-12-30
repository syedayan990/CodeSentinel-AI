package io.github.syedayan990.codesentinel.rag;

import io.github.syedayan990.codesentinel.indexing.IndexingQueue;
import io.github.syedayan990.codesentinel.indexing.IndexingWorker;
import io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimiter;
import io.github.syedayan990.codesentinel.rag.trace.TraceTypes.CallKind;
import io.github.syedayan990.codesentinel.repos.RepoRepository;
import jakarta.persistence.EntityManagerFactory;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.Buffer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;

import javax.sql.DataSource;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Offline proof of the evaluation context's isolation and of the provider attempt bound.
 * A placeholder API key is used; no client is ever called (no network, no cost), and no
 * database, Redis or application component is created.
 */
class EvalContextIsolationTest {

    @Test
    void contextHasOnlyTheOpenAiModelsAndNoApplicationInfrastructure() {
        EvalHttpAttemptGuard guard = new EvalHttpAttemptGuard();
        EvalContext.runner(guard, "placeholder-not-a-real-key").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            for (Class<?> forbidden : new Class<?>[]{IndexingWorker.class, IndexingQueue.class, ChatRateLimiter.class,
                    RedisConnectionFactory.class, StringRedisTemplate.class, Flyway.class, EntityManagerFactory.class,
                    DataSource.class, JdbcTemplate.class, RepoRepository.class, RagService.class,
                    RagStreamService.class, HybridRetriever.class, PermissionFilter.class}) {
                assertThat(ctx).doesNotHaveBean(forbidden);
            }
            for (String name : ctx.getBeanDefinitionNames()) {
                Object bean = ctx.getBean(name);
                if (bean.getClass().getName().startsWith(EvalHttpAttemptGuard.class.getName())) {
                    continue;   // the eval-only HTTP guard customizer itself (test code)
                }
                assertThat(bean.getClass().getName()).as(name).doesNotStartWith("io.github.syedayan990.codesentinel.");
            }
        });
    }

    @Test
    void effectiveClientSettingsProveTheAttemptBound() {
        EvalHttpAttemptGuard guard = new EvalHttpAttemptGuard();
        EvalContext.runner(guard, "placeholder-not-a-real-key").run(ctx -> {
            EvalContext.ClientProof p = EvalContext.prove(ctx, guard);
            assertThat(p.chatTimeout()).isEqualTo(Duration.ofSeconds(125));
            assertThat(p.embeddingTimeout()).isEqualTo(Duration.ofSeconds(15));
            assertThat(p.chatMaxRetries()).isEqualTo(1);
            assertThat(p.embeddingMaxRetries()).isEqualTo(1);
            assertThat(p.chatModel()).isEqualTo("gpt-5.4-mini");
            assertThat(p.maxCompletionTokens()).isEqualTo(1000);
            assertThat(p.embeddingModel()).isEqualTo("text-embedding-3-small");
            assertThat(p.guardOnAllClients()).isTrue();
            assertThat(p.perRequestTimeoutOverride()).isFalse();
            assertThat(p.maxHttpAttemptsPerLogicalCall()).contains(2);
        });
    }

    @Test
    void withoutTheGuardTheAttemptBoundIsUnknownAndTheRunMustBeRefused() {
        EvalHttpAttemptGuard registered = new EvalHttpAttemptGuard();
        EvalHttpAttemptGuard other = new EvalHttpAttemptGuard();
        EvalContext.runner(registered, "placeholder-not-a-real-key").run(ctx ->
                assertThat(EvalContext.prove(ctx, other).maxHttpAttemptsPerLogicalCall()).isEmpty());
    }

    private static Response ok(Request r) {
        return new Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(200).message("OK").build();
    }

    @Test
    void guardCountsAttemptsMakesBodiesOneShotAndRefusesResends() throws Exception {
        EvalHttpAttemptGuard guard = new EvalHttpAttemptGuard();
        Request chat = new Request.Builder().url("https://api.openai.com/v1/chat/completions")
                .post(RequestBody.create("{}", MediaType.get("application/json"))).build();
        AtomicReference<IOException> secondWrite = new AtomicReference<>();
        Interceptor.Chain chain = mock(Interceptor.Chain.class);
        when(chain.request()).thenReturn(chat);
        when(chain.proceed(any())).thenAnswer(inv -> {
            Request sent = inv.getArgument(0);
            assertThat(sent.body().isOneShot()).isTrue();
            sent.body().writeTo(new Buffer());                 // first transmission
            try {
                sent.body().writeTo(new Buffer());             // a silent re-send
            } catch (IOException e) {
                secondWrite.set(e);
            }
            return ok(sent);
        });
        guard.intercept(chain);
        guard.intercept(chain);   // an SDK retry is a new attempt with a fresh body
        assertThat(guard.attempts(CallKind.CHAT)).isEqualTo(2);
        assertThat(guard.attempts(CallKind.EMBEDDING)).isZero();
        assertThat(secondWrite.get()).isNotNull();
        assertThat(guard.refusedResends()).isEqualTo(2);

        Request other = new Request.Builder().url("https://api.openai.com/v1/responses")
                .post(RequestBody.create("{}", MediaType.get("application/json"))).build();
        Interceptor.Chain otherChain = mock(Interceptor.Chain.class);
        when(otherChain.request()).thenReturn(other);
        assertThatThrownBy(() -> guard.intercept(otherChain)).isInstanceOf(IOException.class);
    }

    @Test
    void retrieverKeepsItsReadOnlyTransactionsAndDelegatesPackagePrivateMethods() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.getDataSource()).thenReturn(mock(DataSource.class));
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(), any())).thenReturn(5);
        HybridRetriever r = EvalContext.transactionalRetriever(jdbc, RagTestFixtures.props(24000));
        assertThat(AopUtils.isCglibProxy(r)).isTrue();
        var attr = new AnnotationTransactionAttributeSource(false).getTransactionAttribute(
                HybridRetriever.class.getMethod("retrieve", Long.class, Long.class, String.class, float[].class),
                HybridRetriever.class);
        assertThat(attr).isNotNull();
        assertThat(attr.isReadOnly()).isTrue();
        // Package-private, non-transactional method reaches the real target (fields set).
        assertThat(r.evidenceSource(1L, 2L).totalChunks()).isEqualTo(5);
    }

    @Test
    void readOnlyRepositoryRefusesEveryWrite() {
        RepoRepository repos = EvalContext.readOnlyRepos(mock(JdbcTemplate.class));
        assertThatThrownBy(() -> repos.save(RagTestFixtures.repo(1, 1, "a/b", null)))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> repos.deleteById(1L)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(repos::findAll).isInstanceOf(UnsupportedOperationException.class);
    }
}
