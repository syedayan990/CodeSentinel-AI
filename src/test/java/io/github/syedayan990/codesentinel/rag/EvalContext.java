package io.github.syedayan990.codesentinel.rag;

import com.openai.core.ClientOptions;
import io.github.syedayan990.codesentinel.repos.Repo;
import io.github.syedayan990.codesentinel.repos.RepoRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import okhttp3.OkHttpClient;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.TreeMap;

/**
 * The isolated evaluation context (approved architecture):
 * <ul>
 *   <li>an {@link ApplicationContextRunner} with ONLY the OpenAI chat, embedding and
 *       tool-calling auto-configurations, the real application.yml properties, a meter registry
 *       and the eval-only HTTP guard customizer. No SpringApplication, @SpringBootTest,
 *       application component scan or profile; so no IndexingWorker, IndexingQueue,
 *       ChatRateLimiter, Redis, Flyway, EntityManagerFactory or auto-configured DataSource;</li>
 *   <li>the real RAG components constructed by hand on top of it;</li>
 *   <li>database access through one manually built read-only JDBC path
 *       ({@code default_transaction_read_only=on}), with HybridRetriever's own
 *       {@code @Transactional(readOnly = true)} semantics applied by a transaction proxy so its
 *       {@code SET LOCAL} runs inside a transaction exactly as in production;</li>
 *   <li>ownership verified by the REAL {@link PermissionFilter} over a read-only
 *       {@link RepoRepository} that implements only {@code findById}.</li>
 * </ul>
 */
final class EvalContext {

    private EvalContext() {
    }

    static List<PropertySource<?>> applicationYml() {
        try {
            return new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml"));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static StandardEnvironment ymlEnvironment() {
        StandardEnvironment env = new StandardEnvironment();
        applicationYml().forEach(ps -> env.getPropertySources().addLast(ps));
        return env;
    }

    static RagProperties ragProperties() {
        return Binder.get(ymlEnvironment()).bind("app.rag", RagProperties.class).get();
    }

    static RagStreamProperties streamProperties() {
        return Binder.get(ymlEnvironment()).bind("app.rag.stream", RagStreamProperties.class).get();
    }

    /** The restricted runner. {@code apiKey} may be a placeholder when nothing is called. */
    static ApplicationContextRunner runner(EvalHttpAttemptGuard guard, String apiKey) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ToolCallingAutoConfiguration.class,
                        OpenAiChatAutoConfiguration.class, OpenAiEmbeddingAutoConfiguration.class))
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(OpenAiHttpClientBuilderCustomizer.class, guard::customizer)
                .withInitializer(ctx -> applicationYml()
                        .forEach(ps -> ctx.getEnvironment().getPropertySources().addLast(ps)))
                .withPropertyValues("spring.ai.openai.api-key=" + apiKey);
    }

    // ------------------------------------------------------------------ client proof

    /** Effective client settings, read from the constructed SDK clients (not from configuration). */
    record ClientProof(Duration chatTimeout, int chatMaxRetries, Duration embeddingTimeout, int embeddingMaxRetries,
                       String chatModel, Integer maxCompletionTokens, String embeddingModel, Integer dimensions,
                       boolean guardOnAllClients, boolean perRequestTimeoutOverride) {

        /** Proven maximum of billable transmissions per logical call, or empty when unprovable. */
        Optional<Integer> maxHttpAttemptsPerLogicalCall() {
            if (!guardOnAllClients || perRequestTimeoutOverride || chatMaxRetries != embeddingMaxRetries) {
                return Optional.empty();
            }
            return Optional.of(chatMaxRetries + 1);
        }

        Map<String, String> settings() {
            Map<String, String> m = new TreeMap<>();
            m.put("chat.timeoutPerAttempt", String.valueOf(chatTimeout));
            m.put("chat.maxRetries", String.valueOf(chatMaxRetries));
            m.put("chat.maxCompletionTokens", String.valueOf(maxCompletionTokens));
            m.put("embedding.timeoutPerAttempt", String.valueOf(embeddingTimeout));
            m.put("embedding.maxRetries", String.valueOf(embeddingMaxRetries));
            m.put("embedding.dimensions", String.valueOf(dimensions));
            m.put("http.silentResendsBlocked", String.valueOf(guardOnAllClients));
            return m;
        }
    }

    private static ClientOptions options(Object sdkClient) {
        return (ClientOptions) ReflectionTestUtils.getField(sdkClient, "clientOptions");
    }

    private static boolean hasGuard(ClientOptions o, EvalHttpAttemptGuard guard) {
        Object http = ReflectionTestUtils.getField(o, "originalHttpClient");
        // openai-java wraps the supplied client in PhantomReachableClosingHttpClient(httpClient).
        if (http != null && http.getClass().getSimpleName().equals("PhantomReachableClosingHttpClient")) {
            http = ReflectionTestUtils.getField(http, "httpClient");
        }
        if (!(http instanceof SpringAiOpenAiHttpClient spring)) {
            return false;
        }
        OkHttpClient ok = spring.getOkHttpClient();
        return ok.interceptors().contains(guard);
    }

    static ClientProof prove(ApplicationContext ctx, EvalHttpAttemptGuard guard) {
        OpenAiChatModel chat = ctx.getBean(OpenAiChatModel.class);
        OpenAiEmbeddingModel embedding = ctx.getBean(OpenAiEmbeddingModel.class);
        ClientOptions sync = options(ReflectionTestUtils.getField(chat, "openAiClient"));
        ClientOptions async = options(ReflectionTestUtils.getField(chat, "openAiClientAsync"));
        ClientOptions emb = options(ReflectionTestUtils.getField(embedding, "openAiClient"));
        if (!sync.timeout().request().equals(async.timeout().request()) || sync.maxRetries() != async.maxRetries()) {
            throw new IllegalStateException("Blocking and streaming chat clients differ; cannot bound attempts");
        }
        OpenAiChatOptions chatOpts = (OpenAiChatOptions) ReflectionTestUtils.getField(chat, "options");
        OpenAiEmbeddingOptions embOpts = (OpenAiEmbeddingOptions) ReflectionTestUtils.getField(embedding, "options");
        boolean override = (chatOpts.getTimeout() != null && !chatOpts.getTimeout().equals(sync.timeout().request()))
                || (embOpts.getTimeout() != null && !embOpts.getTimeout().equals(emb.timeout().request()));
        return new ClientProof(sync.timeout().request(), sync.maxRetries(), emb.timeout().request(), emb.maxRetries(),
                chatOpts.getModel(), chatOpts.getMaxCompletionTokens(), embOpts.getModel(), embOpts.getDimensions(),
                hasGuard(sync, guard) && hasGuard(async, guard) && hasGuard(emb, guard), override);
    }

    // ------------------------------------------------------------------ read-only database path

    /** One manually built, read-only JDBC path (no pool, no Spring Boot DataSource). */
    static JdbcTemplate readOnlyJdbc(String url, String user, String password) {
        DriverManagerDataSource ds = new DriverManagerDataSource(url);
        Properties p = new Properties();
        p.setProperty("user", user);
        p.setProperty("password", password);
        p.setProperty("options", "-c default_transaction_read_only=on");
        p.setProperty("readOnly", "true");
        ds.setConnectionProperties(p);
        return new JdbcTemplate(ds);
    }

    /** HybridRetriever with its own @Transactional(readOnly = true) semantics, as the Spring proxy applies them. */
    static HybridRetriever transactionalRetriever(JdbcTemplate jdbc, RagProperties props) {
        HybridRetriever target = new HybridRetriever(jdbc, new KeywordQueryBuilder(), props);
        TransactionInterceptor tx = new TransactionInterceptor(
                new DataSourceTransactionManager(jdbc.getDataSource()),
                new AnnotationTransactionAttributeSource(false));
        ProxyFactory pf = new ProxyFactory(target);
        pf.setProxyTargetClass(true);
        pf.addAdvice(tx);
        return (HybridRetriever) pf.getProxy();
    }

    /** Read-only RepoRepository: findById over JDBC; every other method is refused. */
    static RepoRepository readOnlyRepos(JdbcTemplate jdbc) {
        return (RepoRepository) Proxy.newProxyInstance(RepoRepository.class.getClassLoader(),
                new Class<?>[]{RepoRepository.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "findById" -> {
                            return findRepo(jdbc, (Long) args[0]);
                        }
                        case "toString" -> {
                            return "ReadOnlyRepoRepository";
                        }
                        case "hashCode" -> {
                            return System.identityHashCode(proxy);
                        }
                        case "equals" -> {
                            return proxy == args[0];
                        }
                        default -> throw new UnsupportedOperationException(
                                "Read-only eval repository: " + method.getName() + " is not allowed");
                    }
                });
    }

    private static Optional<Repo> findRepo(JdbcTemplate jdbc, Long id) {
        List<Repo> rows = jdbc.query(
                "SELECT id, user_id, github_repo_id, full_name, default_branch, is_private, last_indexed_sha"
                        + " FROM repos WHERE id = ?",
                (rs, n) -> {
                    Repo r = new Repo(rs.getLong("user_id"), rs.getLong("github_repo_id"), rs.getString("full_name"),
                            rs.getString("default_branch"), rs.getBoolean("is_private"));
                    ReflectionTestUtils.setField(r, "id", rs.getLong("id"));
                    String sha = rs.getString("last_indexed_sha");
                    if (sha != null) {
                        // In-memory only: sets the field on this detached object, never persisted.
                        ReflectionTestUtils.setField(r, "lastIndexedSha", sha);
                    }
                    return r;
                }, id);
        return rows.stream().findFirst();
    }
}
